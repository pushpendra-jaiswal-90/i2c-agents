import random

from i2c.seed import CUSTOMERS, Ledger, bai2, build, edi820, money, transpose


def test_money_formats_cents_as_decimal():
    assert money(0) == "0.00"
    assert money(5) == "0.05"
    assert money(199) == "1.99"
    assert money(1_000_000) == "10000.00"


def test_transpose_swaps_two_adjacent_digits():
    rng = random.Random(0)
    out = transpose("INV-12345", rng)
    assert out != "INV-12345"
    assert len(out) == len("INV-12345")
    assert sorted(out) == sorted("INV-12345")


def test_ledger_generates_unique_invoice_ids_for_same_customer():
    rng = random.Random(0)
    led = Ledger(rng)
    invs = led.take("RTL-001", 20)
    ids = [i["invoice_id"] for i in invs]
    assert len(set(ids)) == 20
    assert all(i["customer_id"] == "RTL-001" for i in invs)
    assert all(200_000 <= i["amount_cents"] <= 6_000_000 for i in invs)


def test_edi820_totals_match_line_payments():
    lines = [
        {"ref": "INV-1", "paid": 10_000, "invoice_amount": 10_000, "adx": []},
        {"ref": "INV-2", "paid": 4_500, "invoice_amount": 5_000, "adx": [(500, "PROMO")]},
    ]
    doc = edi820("BREF0001", "RTL-001", lines)
    assert "BPR*C*145.00*C*ACH*CTX" in doc
    assert "TRN*1*BREF0001" in doc
    assert "RMR*IV*INV-1*PI*100.00*100.00" in doc
    assert "RMR*IV*INV-2*PI*45.00*50.00" in doc
    assert "ADX*-5.00*PROMO" in doc
    assert doc.endswith("~\n")


def test_build_is_deterministic_for_same_seed():
    led1, pays1 = build(seed=7)
    led2, pays2 = build(seed=7)
    assert [p["bank_ref"] for p in pays1] == [p["bank_ref"] for p in pays2]
    assert [p["amount_cents"] for p in pays1] == [p["amount_cents"] for p in pays2]
    assert [i["invoice_id"] for i in led1.invoices] == [i["invoice_id"] for i in led2.invoices]


def test_build_includes_all_scenarios_and_the_signature_payment():
    _, payments = build(seed=7)
    scenarios = {p["gold"]["scenario"] for p in payments}
    assert scenarios == {
        "clean", "short_pay", "transposed_ref", "partial", "overpayment",
        "no_remittance", "unmatched", "unknown_invoice", "large_short_pay",
    }
    large = [p for p in payments if p["gold"]["scenario"] == "large_short_pay"]
    assert len(large) == 1
    assert large[0]["amount_cents"] == 48_731_042
    assert large[0]["customer_id"] == "RTL-001"
    assert large[0]["gold"]["disposition"] == "awaiting_approval"


def test_build_payments_without_remittance_have_no_edi():
    _, payments = build(seed=7)
    no_remit_scenarios = {"no_remittance", "unmatched"}
    for p in payments:
        if p["gold"]["scenario"] in no_remit_scenarios:
            assert p["edi"] is None
        else:
            assert p["edi"] is not None


def test_bai2_header_and_totals():
    payments = [
        {"bank_ref": "BREF0001", "amount_cents": 10_000, "customer_id": "RTL-001"},
        {"bank_ref": "BREF0002", "amount_cents": 25_500, "customer_id": "RTL-002"},
    ]
    doc = bai2(payments)
    assert doc.startswith("01,BANKOFI2C,SUPPLIER,")
    assert "03,000123456789,USD,010,35500,,/" in doc
    assert "16,165,10000,0,BREF0001,RTL-001,ACH CREDIT " + CUSTOMERS["RTL-001"].upper() + "/" in doc
    assert "16,165,25500,0,BREF0002,RTL-002,ACH CREDIT " + CUSTOMERS["RTL-002"].upper() + "/" in doc
    assert doc.strip().endswith("/")
