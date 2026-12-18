"""Cash Application agent: a fixed pipeline, not a free-roaming chatbot.

  ingest -> match -> classify -> disposition -> post (or pause at the gate) -> explain -> record

Commands:
  python -m i2c.cash_app run                              process every payment in the bank file
  python -m i2c.cash_app approve <case_id> --approver NAME  a named approver signs off
  python -m i2c.cash_app resume                           post cases whose approval arrived
"""
import argparse
import asyncio
import uuid

import psycopg
from psycopg.types.json import Jsonb

from .config import AGENT_ID, AUTO_POST_TYPES, DATABASE_URL, MIN_CONFIDENCE_TO_POST
from .explain import explain
from .mcp_tools import ToolError, Tools

SERVERS = ["bank-remittance", "scoring", "erp-ar"]


def save_case(db, case: dict):
    db.execute(
        """INSERT INTO cases(case_id, run_id, payment_ref, customer_id, amount_cents, status, exception_type,
                             confidence, match, explanation, updated_at)
           VALUES (%(case_id)s, %(run_id)s, %(payment_ref)s, %(customer_id)s, %(amount_cents)s, %(status)s,
                   %(exception_type)s, %(confidence)s, %(match)s, %(explanation)s, now())
           ON CONFLICT (payment_ref) DO UPDATE SET run_id = EXCLUDED.run_id, status = EXCLUDED.status,
             exception_type = EXCLUDED.exception_type, confidence = EXCLUDED.confidence, match = EXCLUDED.match,
             explanation = EXCLUDED.explanation, updated_at = now()""",
        {**case, "match": Jsonb(case["match"])})


async def post(tools: Tools, case: dict, approval_token: str | None = None) -> str:
    """Dry-run first, then post. Returns the resulting case status."""
    m = case["match"]
    args = {"payment_ref": case["payment_ref"], "idempotency_key": f"cashapp:{case['payment_ref']}",
            "total_cents": case["amount_cents"] - m["unapplied_cents"],
            "applications": m["applications"], "dry_run": True}
    await tools.call("erp-ar", "post_application", args)  # validates against live balances, writes nothing
    if approval_token:
        args["approval_token"] = approval_token
    try:
        await tools.call("erp-ar", "post_application", {**args, "dry_run": False})
        return "posted"
    except ToolError as e:
        if e.code == "approval_required":
            return "awaiting_approval"  # the run pauses here; `resume` picks it up after sign-off
        raise


async def process(tools: Tools, run_id: str, item: dict) -> dict:
    ref = item["bank_ref"]
    rem = await tools.call("bank-remittance", "get_remittance", {"bank_ref": ref})
    lines = rem["remittance"]["lines"] if rem.get("found") else []
    open_items = (await tools.call("erp-ar", "get_open_items", {"customer_id": item["customer_id"]}))["items"]
    match = await tools.call("scoring", "match_payment", {
        "amount_cents": item["amount_cents"], "remittance_lines": lines,
        "open_items": [{"invoice_id": o["invoice_id"], "customer_id": o["customer_id"], "open_cents": o["open_cents"]}
                       for o in open_items]})
    case = {"case_id": f"CASE-{ref}", "run_id": run_id, "payment_ref": ref, "customer_id": item["customer_id"],
            "amount_cents": item["amount_cents"], "exception_type": match["exception_type"],
            "confidence": match["confidence"], "match": match, "status": "needs_review"}

    # Code disposes: only high-confidence, well-understood exceptions are posted without a person.
    if match["exception_type"] in AUTO_POST_TYPES and match["confidence"] >= MIN_CONFIDENCE_TO_POST:
        try:
            case["status"] = await post(tools, case)
        except ToolError as e:
            case["status"] = "needs_review"
            match["notes"].append(f"posting refused: {e.code}")
    case["explanation"] = explain(case)
    return case


async def run():
    run_id = f"run-{uuid.uuid4().hex[:8]}"
    async with Tools(AGENT_ID, run_id, SERVERS) as tools:
        bank = await tools.call("bank-remittance", "get_bank_items")
        print(f"{run_id}: {len(bank['items'])} payments in {', '.join(bank['files'])}")
        with psycopg.connect(DATABASE_URL, autocommit=True) as db:
            done = {r[0] for r in db.execute("SELECT payment_ref FROM cases WHERE status = 'posted'")}
            counts: dict[str, int] = {}
            for item in bank["items"]:
                if item["bank_ref"] in done:
                    continue  # idempotent re-runs: never touch a posted payment again
                case = await process(tools, run_id, item)
                save_case(db, case)
                counts[case["status"]] = counts.get(case["status"], 0) + 1
                print(f"  {case['payment_ref']}  ${case['amount_cents'] / 100:>12,.2f}  "
                      f"{case['exception_type']:<14} conf {case['confidence']:.2f}  -> {case['status']}")
    print("summary:", ", ".join(f"{k} {v}" for k, v in sorted(counts.items())))


def approve(case_id: str, approver: str):
    with psycopg.connect(DATABASE_URL, autocommit=True) as db:
        row = db.execute("SELECT amount_cents, match, status FROM cases WHERE case_id = %s", (case_id,)).fetchone()
        if not row:
            raise SystemExit(f"no case {case_id}")
        amount, match, status = row
        if status != "awaiting_approval":
            raise SystemExit(f"{case_id} is {status}, not awaiting approval")
        token = f"apv-{uuid.uuid4().hex}"
        # The token covers exactly the amount being posted, nothing more.
        db.execute("INSERT INTO approvals(token, case_id, amount_cents, approver) VALUES (%s,%s,%s,%s)",
                   (token, case_id, amount - match["unapplied_cents"], approver))
    print(f"{case_id} approved by {approver}")


async def resume():
    run_id = f"run-{uuid.uuid4().hex[:8]}"
    with psycopg.connect(DATABASE_URL, autocommit=True) as db:
        rows = db.execute("""SELECT c.case_id, c.payment_ref, c.customer_id, c.amount_cents, c.match, a.token
                             FROM cases c JOIN approvals a USING (case_id)
                             WHERE c.status = 'awaiting_approval'""").fetchall()
        if not rows:
            print("nothing to resume")
            return
        async with Tools(AGENT_ID, run_id, ["erp-ar"]) as tools:
            for case_id, ref, cust, amount, match, token in rows:
                case = {"case_id": case_id, "run_id": run_id, "payment_ref": ref, "customer_id": cust,
                        "amount_cents": amount, "match": match, "exception_type": match["exception_type"],
                        "confidence": match["confidence"]}
                case["status"] = await post(tools, case, approval_token=token)
                case["explanation"] = explain(case)
                save_case(db, case)
                print(f"  {ref} resumed with approval -> {case['status']}")


def main():
    p = argparse.ArgumentParser(prog="cash_app")
    sub = p.add_subparsers(dest="cmd", required=True)
    sub.add_parser("run")
    a = sub.add_parser("approve"); a.add_argument("case_id"); a.add_argument("--approver", required=True)
    sub.add_parser("resume")
    args = p.parse_args()
    if args.cmd == "run":
        asyncio.run(run())
    elif args.cmd == "approve":
        approve(args.case_id, args.approver)
    else:
        asyncio.run(resume())


if __name__ == "__main__":
    main()
