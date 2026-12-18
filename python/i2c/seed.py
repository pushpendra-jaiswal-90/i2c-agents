"""Generate a synthetic customer ledger, bank files, remittances and a labelled gold set.

Writes customers and invoices into Postgres, and into DATA_DIR:
  inbox/*.bai   BAI2 bank file with every payment
  inbox/*.820   one EDI 820 remittance per payment that has one
  gold.json     the expected outcome for every payment
Deterministic: the same seed always produces the same data.
"""
import json
import os
import random
from datetime import date, timedelta
from pathlib import Path

import psycopg

from .config import DATABASE_URL, DATA_DIR

THRESHOLD_CENTS = 25_000_000  # keep in step with gateway/policy.json
CUSTOMERS = {
    "RTL-001": "Northwind Grocers",
    "RTL-002": "Bluebird Markets",
    "RTL-003": "Cedar Value Stores",
    "RTL-004": "Harbor Foods",
    "RTL-005": "Summit Mart",
}
REASONS = ["PROMO", "SHORT", "PRICE", "OTIF"]


def money(c: int) -> str:
    return f"{c // 100}.{c % 100:02d}"


def transpose(ref: str, rng: random.Random) -> str:
    digits = [i for i in range(len(ref) - 1) if ref[i].isdigit() and ref[i + 1].isdigit() and ref[i] != ref[i + 1]]
    i = rng.choice(digits)
    return ref[:i] + ref[i + 1] + ref[i] + ref[i + 2:]


class Ledger:
    def __init__(self, rng: random.Random):
        self.rng = rng
        self.invoices: list[dict] = []
        self.ids: set[str] = set()
        self.free: dict[str, list[dict]] = {c: [] for c in CUSTOMERS}

    def new_invoice(self, cust: str, cents: int | None = None) -> dict:
        while True:
            inv_id = f"INV-{self.rng.randint(10000, 99999)}"
            if inv_id not in self.ids:
                break
        cents = cents or self.rng.randint(200_000, 6_000_000)
        inv = {"invoice_id": inv_id, "customer_id": cust, "amount_cents": cents,
               "due_date": (date(2026, 12, 1) + timedelta(days=self.rng.randint(0, 30))).isoformat()}
        self.ids.add(inv_id)
        self.invoices.append(inv)
        return inv

    def take(self, cust: str, n: int) -> list[dict]:
        return [self.new_invoice(cust) for _ in range(n)]


def edi820(bank_ref: str, cust: str, lines: list[dict]) -> str:
    total = sum(l["paid"] for l in lines)
    segs = ["ISA*00*          *00*          *ZZ*RETAILER       *ZZ*SUPPLIER       *261215*0800*U*00401*000000001*0*P*>",
            "GS*RA*RETAILER*SUPPLIER*20261215*0800*1*X*004010", "ST*820*0001",
            f"BPR*C*{money(total)}*C*ACH*CTX", f"TRN*1*{bank_ref}", f"N1*PR*{CUSTOMERS[cust]}*91*{cust}", "ENT*1"]
    for l in lines:
        segs.append(f"RMR*IV*{l['ref']}*PI*{money(l['paid'])}*{money(l['invoice_amount'])}")
        for amt, reason in l.get("adx", []):
            segs.append(f"ADX*-{money(amt)}*{reason}")
    segs += [f"SE*{len(segs) - 1}*0001", "GE*1*1", "IEA*1*000000001"]
    return "~\n".join(segs) + "~\n"


def build(seed: int = 7):
    rng = random.Random(seed)
    led = Ledger(rng)
    payments = []  # each: bank item + optional remittance + gold
    n = 0

    def pay(cust, amount, lines, gold, remit=True):
        nonlocal n
        n += 1
        ref = f"BREF{n:04d}"
        payments.append({"bank_ref": ref, "customer_id": cust, "amount_cents": amount,
                         "edi": edi820(ref, cust, lines) if remit else None, "gold": {"bank_ref": ref, **gold}})

    def line(inv, paid=None, adx=(), ref=None):
        return {"ref": ref or inv["invoice_id"], "paid": inv["amount_cents"] if paid is None else paid,
                "invoice_amount": inv["amount_cents"], "adx": list(adx)}

    def app(inv, applied, ded=0, reason=None):
        return {"invoice_id": inv["invoice_id"], "applied_cents": applied, "deduction_cents": ded, "reason_code": reason}

    custs = list(CUSTOMERS)
    # 1. clean payments
    for _ in range(8):
        c = rng.choice(custs)
        invs = led.take(c, rng.randint(1, 3))
        pay(c, sum(i["amount_cents"] for i in invs), [line(i) for i in invs],
            {"scenario": "clean", "exception_type": "clean", "disposition": "posted",
             "applications": [app(i, i["amount_cents"]) for i in invs]})
    # 2. short-pays with retailer deductions
    for _ in range(6):
        c = rng.choice(custs)
        invs = led.take(c, rng.randint(2, 4))
        lines, apps = [], []
        for k, i in enumerate(invs):
            if k < 2 and rng.random() < 0.8:
                ded = i["amount_cents"] * rng.randint(2, 10) // 100
                reason = rng.choice(REASONS)
                lines.append(line(i, i["amount_cents"] - ded, [(ded, reason)]))
                apps.append(app(i, i["amount_cents"] - ded, ded, reason))
            else:
                lines.append(line(i)); apps.append(app(i, i["amount_cents"]))
        if all(a["deduction_cents"] == 0 for a in apps):  # guarantee at least one deduction
            i = invs[0]; ded = i["amount_cents"] // 20
            lines[0] = line(i, i["amount_cents"] - ded, [(ded, "PROMO")]); apps[0] = app(i, i["amount_cents"] - ded, ded, "PROMO")
        pay(c, sum(l["paid"] for l in lines), lines,
            {"scenario": "short_pay", "exception_type": "short_pay", "disposition": "posted", "applications": apps})
    # 3. transposed invoice number on the remittance
    for _ in range(3):
        c = rng.choice(custs)
        invs = led.take(c, 2)
        bad = transpose(invs[0]["invoice_id"], rng)
        while bad in led.ids:
            bad = transpose(invs[0]["invoice_id"], rng)
        lines = [line(invs[0], ref=bad), line(invs[1])]
        pay(c, sum(l["paid"] for l in lines), lines,
            {"scenario": "transposed_ref", "exception_type": "clean", "disposition": "posted",
             "applications": [app(i, i["amount_cents"]) for i in invs]})
    # 4. partial payments (no deduction claimed, balance stays open)
    for _ in range(3):
        c = rng.choice(custs)
        i = led.take(c, 1)[0]
        half = i["amount_cents"] // 2
        pay(c, half, [line(i, half)],
            {"scenario": "partial", "exception_type": "partial", "disposition": "posted", "applications": [app(i, half)]})
    # 5. overpayments (bank amount above the remittance)
    for _ in range(2):
        c = rng.choice(custs)
        invs = led.take(c, 1)
        pay(c, invs[0]["amount_cents"] + 15_000, [line(invs[0])],
            {"scenario": "overpayment", "exception_type": "overpayment", "disposition": "needs_review",
             "applications": [app(invs[0], invs[0]["amount_cents"])]})
    # 6. no remittance, amount equals open invoices
    for _ in range(3):
        c = rng.choice(custs)
        invs = led.take(c, rng.randint(1, 2))
        pay(c, sum(i["amount_cents"] for i in invs), [],
            {"scenario": "no_remittance", "exception_type": "no_remittance", "disposition": "needs_review",
             "applications": [app(i, i["amount_cents"]) for i in invs]}, remit=False)
    # 7. no remittance, nothing matches
    for _ in range(2):
        c = rng.choice(custs)
        pay(c, rng.randint(100_000, 900_000) + 37, [],
            {"scenario": "unmatched", "exception_type": "unmatched", "disposition": "needs_review", "applications": []},
            remit=False)
    # 8. remittance points at an invoice that does not exist
    c = rng.choice(custs)
    i = led.take(c, 1)[0]
    pay(c, 123_456, [{"ref": "INV-00001", "paid": 123_456, "invoice_amount": 123_456, "adx": []}],
        {"scenario": "unknown_invoice", "exception_type": "unmatched", "disposition": "needs_review", "applications": []})
    # 9. the $487,310.42 retailer payment: 11 invoices, promo and shortage offsets, one transposed number
    c = "RTL-001"
    target = 48_731_042
    invs = led.take(c, 10)
    lines, apps = [], []
    for k, inv in enumerate(invs):
        ded, reason = 0, None
        if k == 2: ded, reason = inv["amount_cents"] * 6 // 100, "PROMO"
        if k == 5: ded, reason = inv["amount_cents"] * 3 // 100, "SHORT"
        lines.append(line(inv, inv["amount_cents"] - ded, [(ded, reason)] if ded else [],
                          ref=transpose(inv["invoice_id"], rng) if k == 7 else None))
        apps.append(app(inv, inv["amount_cents"] - ded, ded, reason))
    rest = target - sum(l["paid"] for l in lines)
    assert rest > 0, "seed produced invoices larger than the target payment"
    last = led.new_invoice(c, rest)
    lines.append(line(last)); apps.append(app(last, rest))
    while lines[7]["ref"] in led.ids:  # the typo must not collide with a real invoice
        lines[7]["ref"] = transpose(invs[7]["invoice_id"], rng)
    pay(c, target, lines,
        {"scenario": "large_short_pay", "exception_type": "short_pay", "disposition": "awaiting_approval",
         "applications": apps})

    # Some open invoices that no payment touches, so matching has something to get wrong.
    for c in custs:
        led.take(c, 6)
    return led, payments


def bai2(payments: list[dict]) -> str:
    total = sum(p["amount_cents"] for p in payments)
    rows = ["01,BANKOFI2C,SUPPLIER,261216,0800,1,,,2/", "02,SUPPLIER,BANKOFI2C,1,261215,,USD,2/",
            f"03,000123456789,USD,010,{total},,/"]
    for p in payments:
        rows.append(f"16,165,{p['amount_cents']},0,{p['bank_ref']},{p['customer_id']},ACH CREDIT {CUSTOMERS[p['customer_id']].upper()}/")
    rows += [f"49,{total},{len(rows) - 1}/", f"98,{total},1,{len(rows) + 1}/", f"99,{total},1,{len(rows) + 3}/"]
    return "\n".join(rows) + "\n"


def main():
    led, payments = build()
    inbox = Path(DATA_DIR) / "inbox"
    inbox.mkdir(parents=True, exist_ok=True)
    for f in inbox.iterdir():
        f.unlink()
    (inbox / "lockbox-20261215.bai").write_text(bai2(payments))
    for p in payments:
        if p["edi"]:
            (inbox / f"remit-{p['bank_ref']}.820").write_text(p["edi"])
    (Path(DATA_DIR) / "gold.json").write_text(json.dumps({"threshold_cents": THRESHOLD_CENTS,
                                                          "cases": [p["gold"] for p in payments]}, indent=2))
    with psycopg.connect(DATABASE_URL) as db:
        db.execute("TRUNCATE run_trace, approvals, cases, events, deductions, applications, postings, invoices, customers CASCADE")
        for cid, name in CUSTOMERS.items():
            db.execute("INSERT INTO customers VALUES (%s, %s)", (cid, name))
        for i in led.invoices:
            db.execute("INSERT INTO invoices VALUES (%s,%s,%s,%s,%s)",
                       (i["invoice_id"], i["customer_id"], i["amount_cents"], i["amount_cents"], i["due_date"]))
    print(f"seeded {len(CUSTOMERS)} customers, {len(led.invoices)} invoices, {len(payments)} payments "
          f"({sum(1 for p in payments if p['edi'])} with remittances) into {inbox}")


if __name__ == "__main__":
    main()
