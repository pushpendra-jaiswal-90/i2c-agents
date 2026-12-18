"""Score the agent against the gold set: exception type, applications to the cent, and disposition.

Reports per scenario and money-weighted, as the study book recommends, and exits non-zero
if the release gate fails, so this can run in CI.
"""
import json
import sys
from pathlib import Path

import psycopg

from .config import DATABASE_URL, DATA_DIR

GATE = 0.95  # share of payments (and of dollars) that must be fully right


def norm(apps):
    return sorted((a["invoice_id"], a["applied_cents"], a["deduction_cents"], a.get("reason_code")) for a in apps)


def main():
    gold = json.loads((Path(DATA_DIR) / "gold.json").read_text())["cases"]
    with psycopg.connect(DATABASE_URL) as db:
        got = {r[0]: r[1:] for r in db.execute("SELECT payment_ref, exception_type, status, match, amount_cents FROM cases")}
        trace = db.execute("SELECT decision, reason, count(*) FROM run_trace GROUP BY 1, 2 ORDER BY 1, 2").fetchall()
    rows, by_scn = [], {}
    for g in gold:
        exc, status, match, amount = got.get(g["bank_ref"], (None, None, {}, 0))
        ok_exc = exc == g["exception_type"]
        ok_apps = norm(match.get("applications", [])) == norm(g["applications"])
        ok_disp = status == g["disposition"]
        ok = ok_exc and ok_apps and ok_disp
        rows.append((g, ok, amount))
        s = by_scn.setdefault(g["scenario"], [0, 0, 0, 0])
        s[0] += 1; s[1] += ok_exc; s[2] += ok_apps; s[3] += ok_disp
        if not ok:
            print(f"MISS {g['bank_ref']} {g['scenario']}: exception {exc} vs {g['exception_type']}, "
                  f"status {status} vs {g['disposition']}, applications {'ok' if ok_apps else 'differ'}")
    print(f"\n{'scenario':<18}{'n':>3}{'exception':>11}{'applied':>9}{'disposition':>13}")
    for k, (n, e, a, d) in by_scn.items():
        print(f"{k:<18}{n:>3}{e / n:>11.0%}{a / n:>9.0%}{d / n:>13.0%}")
    acc = sum(ok for _, ok, _ in rows) / len(rows)
    money = sum(a for _, ok, a in rows if ok) / max(1, sum(a for _, _, a in rows))
    print(f"\nfully correct: {acc:.1%} of payments, {money:.1%} of dollars  (gate {GATE:.0%})")
    print("gateway decisions:", ", ".join(f"{d}{'/' + r if r else ''} {n}" for d, r, n in trace))
    if acc < GATE or money < GATE:
        print("RELEASE GATE: FAIL"); sys.exit(1)
    print("RELEASE GATE: PASS")


if __name__ == "__main__":
    main()
