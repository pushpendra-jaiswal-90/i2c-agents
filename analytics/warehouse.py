"""Generate standalone, synthetic AR/AP marts. Never read app data or cloud credentials."""
import argparse
import json
import math
import random
from datetime import date, timedelta
from pathlib import Path

import duckdb
import fakesnow
import pyarrow as pa
import pyarrow.parquet as pq
import snowflake.connector
import sqlglot

ROOT = Path(__file__).resolve().parent
OUT = ROOT.parent / "data" / "warehouse" / "mixed"
AS_OF = date(2026, 12, 18)
FIRMS = [("acme-in", "INR", 100), ("acme-us", "USD", 100),
         ("sharma-ca", "INR", 16), ("iyer-cs", "INR", 20), ("mehta-law", "INR", 25)]
UNITS = {"INR": 84, "USD": 1, "EUR": 0.93, "GBP": 0.78, "AED": 3.6725}
INPUTS = ["invoices", "bank_feed", "allocations", "parties", "fx_rates"]


def rates(tenant):
    # Deterministic synthetic paths in units per USD. Store each cross as millionths.
    for lag in range(715):
        d = AS_OF - timedelta(days=lag)
        units = {c: x if c in ("USD","AED") else x * (1 + .04*math.sin(lag/71+i) + .012*math.sin(lag/11+i))
                 for i,(c,x) in enumerate(UNITS.items())}
        for c in units:
            for reporting in units:
                yield dict(tenant_id=tenant, rate_date=d, currency=c, reporting=reporting,
                           rate_ppm=round(1_000_000 * units[reporting]/units[c]))


def convert(amount, ppm):
    return (1 if amount >= 0 else -1) * ((abs(amount)*ppm+500000)//1000000)


def generate(folder, tenant, base, scale, n, seed):
    rng = random.Random(seed)
    parties, invoices, feed, allocations = [], [], [], []
    fx = list(rates(tenant))
    quotes = {(r["rate_date"],r["currency"],r["reporting"]):r["rate_ppm"] for r in fx}
    expected = {(s,c): [0]*7 for s in ("AR", "AP") for c in UNITS}
    verified = {(s,c,r): [0]*5 for s,c in expected for r in UNITS}
    for side in ("AR","AP"):
        for j in range(250):
            parties.append(dict(tenant_id=tenant, party_id=f"{side}-{j:03}", side=side,
                                display_name=("Customer" if side=="AR" else "Supplier")+f" {j:03}"))
    tick = 0
    for k in range(n):
        side = "AP" if k % 3 == 0 else "AR"
        num = rng.randrange(250)
        party = f"{side}-{num:03}"
        inv = f"{side}-{k:07}"
        issued = AS_OF - timedelta(days=rng.randrange(715))
        due = issued + timedelta(days=rng.choice([15, 30, 30, 45, 60]))
        currency = base if rng.random()<.45 else rng.choice(list(UNITS))
        face = round(UNITS[currency] * scale / 100 * rng.choice([10000, 25000, 50000, 100000, 125000, rng.randint(5000, 500000)]))
        invoices.append(dict(tenant_id=tenant, invoice_id=inv, party_id=party, side=side,
                             currency=currency, issue_date=issued, due_date=due, face_minor=face, as_of_date=AS_OF))
        paid = 0
        settlements = {}
        cash = dict.fromkeys(UNITS, 0)
        def post(d, amount, reversal_of=None):
            nonlocal paid, tick
            if d > AS_OF:
                return None
            tick += 1
            pay = f"P{tick:08}"
            ref = rng.choices([inv, None, "UNKNOWN-"+inv], weights=[67, 27, 6])[0]
            if reversal_of:
                value_ccy, original_amount, quote_date = settlements[reversal_of]
                value_amount = -original_amount
            else:
                value_ccy = base if currency != base and rng.random()<.35 else currency
                quote_date = d
                value_amount = convert(amount,quotes[d,currency,value_ccy])
            settlements[pay] = value_ccy, value_amount, quote_date
            for reporting in UNITS:
                cash[reporting] += convert(value_amount,quotes[quote_date,value_ccy,reporting])
            event = dict(settlement_currency=value_ccy, settlement_minor=value_amount, fx_date=quote_date,
                         tenant_id=tenant, event_id=len(feed)+1, payment_id=pay, party_id=party, side=side,
                         currency=currency, value_date=d, cash_minor=amount, remarks=ref, reversal_of=reversal_of)
            feed.append(event)
            if rng.random() < .035:
                feed.append(dict(event, event_id=len(feed)+1))
            allocations.append(dict(tenant_id=tenant,payment_id=pay,invoice_id=inv))
            paid += amount
            return pay
        scenario = rng.random()
        first = due + timedelta(days=rng.randint(-10, 9) + (num % 6)**2)
        if scenario < .65:
            post(first, face)
        elif scenario < .91:
            part = face * rng.choice([25, 50, 75]) // 100
            post(first, part)
            if scenario < .85:
                post(first + timedelta(days=rng.randint(7, 60)), face-part)
        elif scenario < .95:
            original = post(first, face)
            if original:
                post(first + timedelta(days=4), -face, original)
                if scenario < .94:
                    post(first + timedelta(days=19), face)
        balance = face-paid
        age = (AS_OF-due).days
        actual = [1, face, paid, balance, balance if age>0 else 0, int(0<paid<face), balance if -30<=age<=0 else 0]
        expected[side,currency] = [a+b for a,b in zip(expected[side,currency],actual)]
        for r in UNITS:
            book = convert(face,quotes[issued,currency,r])
            original_open = convert(balance,quotes[issued,currency,r])
            current = convert(balance,quotes[AS_OF,currency,r])
            sign = 1 if side=="AR" else -1
            result = [book, cash[r], current, sign*(cash[r]-book+original_open), sign*(current-original_open)]
            key = side,currency,r
            verified[key] = [a+b for a,b in zip(verified[key],result)]
    for name, rows in zip(INPUTS, [invoices, feed, allocations, parties, fx]):
        pq.write_table(pa.Table.from_pylist(rows), folder / (name+".parquet"), compression="zstd")
    return ([(tenant,s,c,*expected[s,c]) for s,c in sorted(expected)],
            [(*key,*verified[key]) for key in sorted(verified)], len(feed), len(allocations))


def dialect(sql, source, target):
    return sqlglot.transpile(sql, read=source, write=target, pretty=True, unsupported_level=sqlglot.ErrorLevel.RAISE)


def run(args):
    OUT.mkdir(parents=True,exist_ok=True)
    source = (ROOT/"snowflake.sql").read_text()
    spark = dialect(source, "snowflake", "databricks")
    (OUT/"databricks.sql").write_text(";\n\n".join(spark)+";\n")
    native = dialect(source, "snowflake", "duckdb")
    (OUT/"duckdb.sql").write_text(";\n\n".join(native)+";\n")
    summaries = []
    checks = ["SELECT * FROM portfolio ORDER BY side,currency",
              "SELECT side,currency,evidence,COUNT(*) FROM match_review GROUP BY side,currency,evidence ORDER BY 1,2,3",
              "SELECT * FROM party_history ORDER BY side,currency,party_id",
              "SELECT side,currency,reporting,aging,COUNT(*),SUM(open_reporting) FROM fx_items GROUP BY side,currency,reporting,aging ORDER BY 1,2,3,4",
              "SELECT side,currency,reporting,booked,net_cash,open_reporting,realized,unrealized FROM fx_portfolio ORDER BY 1,2,3"]
    for ix, (tenant,ccy,scale) in enumerate(FIRMS):
        folder = OUT/tenant
        folder.mkdir(exist_ok=True)
        truth, verified, raw, unique = generate(folder,tenant,ccy,scale,args.invoices,args.seed+ix)
        imports = []
        for table in INPUTS:
            path = str(folder/(table+".parquet")).replace("'","''")
            imports.append(f"CREATE OR REPLACE TABLE {table} AS SELECT * FROM read_parquet('{path}')")
        with duckdb.connect(str(folder/"finance.duckdb")) as db:
            for sql in imports+native:
                db.execute(sql)
            expected = [db.execute(q).fetchall() for q in checks]
            assert expected[0]==truth
            assert expected[4]==verified
            assert db.execute("SELECT count(*) FROM fx_items WHERE booked+IF(side='AR',1,-1)*(realized+unrealized)<>net_cash+open_reporting").fetchone()[0]==0
            assert db.execute("SELECT COUNT(*) FROM fx_items").fetchone()[0]==5*args.invoices
            assert db.execute("SELECT COUNT(*) FROM fx_portfolio").fetchone()[0]==50
            assert db.execute("SELECT COUNT(*) FROM fx_items WHERE reporting=currency AND (open_reporting<>open_minor OR unrealized<>0)").fetchone()[0]==0
            assert db.execute("SELECT COUNT(*) FROM fx_items WHERE open_minor=0 AND unrealized<>0").fetchone()[0]==0
            assert db.execute("SELECT COUNT(*) FROM fx_items WHERE payment_state='Unpaid' AND realized<>0").fetchone()[0]==0
            assert db.execute("SELECT COUNT(*) FROM payments WHERE reversal_of IS NOT NULL AND cash_minor>=0").fetchone()[0]==0
            def records(query):
                result = db.execute(query)
                names = [x[0] for x in result.description]
                return [dict(zip(names,row)) for row in result.fetchall()]
            totals = records("SELECT * FROM fx_portfolio ORDER BY side,currency,reporting")
            examples = records("""SELECT side,currency,reporting,invoice_id,face_minor,paid_minor,open_minor,
                     booked,net_cash,open_reporting,realized,unrealized, issue_date::VARCHAR AS issued,
                     last_activity::VARCHAR AS paid_on FROM fx_items WHERE payment_state='Partial'
                     QUALIFY ROW_NUMBER() OVER (PARTITION BY side,currency,reporting ORDER BY invoice_id)=1
                     ORDER BY side,currency,reporting""")
            cross = db.execute("SELECT count(*) FROM payments WHERE settlement_currency<>currency").fetchone()[0]
            assert db.execute("SELECT COUNT(*) FROM payments").fetchone()[0]==unique
            assert db.execute("SELECT COUNT(*) FROM open_items WHERE open_minor<0 OR paid_minor<0").fetchone()[0]==0
            for name in ("portfolio","open_items","party_history","match_review","fx_items","fx_portfolio"):
                db.execute(f"COPY {name} TO ? (FORMAT PARQUET, COMPRESSION ZSTD)",[str(folder/(name+".parquet"))])
            # Reparse emitted Databricks SQL and execute it in DuckDB. No Databricks runtime involved.
            for sql in dialect((OUT/"databricks.sql").read_text(),"databricks","duckdb"):
                db.execute(sql)
            assert [db.execute(q).fetchall() for q in checks]==expected
            for sql in native:
                db.execute(sql)
        with fakesnow.patch():
            with snowflake.connector.connect(account="local", user="synthetic", database="I2C", schema="PUBLIC") as conn:
                cur=conn.cursor()
                for sql in imports + [s.strip() for s in source.split(";") if s.strip()]:
                    cur.execute(sql)
                for q, rows in zip(checks, expected):
                    got=cur.execute(q).fetchall()
                    assert got==rows, (q,got[:2],rows[:2])
        summary=dict(tenant=tenant, currency=ccy, raw=raw, unique=unique, cross=cross, portfolio=totals, examples=examples,
                     evidence=expected[1], aging=expected[3])
        summaries.append(summary)
        print(tenant, args.invoices, "documents,", raw, "bank events,", unique, "movements, checks passed")
    (OUT/"results.json").write_text(json.dumps(dict(as_of=str(AS_OF),seed=args.seed,currencies=list(UNITS),firms=summaries),indent=2))
    template = (ROOT/"dashboard.html").read_text()
    (OUT/"dashboard.html").write_text(template.replace("__RESULTS__", (OUT/"results.json").read_text()))
    if args.preview:
        compact = {f["tenant"]:dict(base=f["currency"],portfolio=f["portfolio"],examples=f["examples"]) for f in summaries}
        (ROOT.parent/"web/lib/demo-fx.json").write_text(json.dumps(dict(date=str(AS_OF),firms=compact),separators=(",",":")))
    print(OUT)


if __name__=="__main__":
    parser=argparse.ArgumentParser()
    parser.add_argument("--seed",type=int,default=421)
    parser.add_argument("--invoices",type=int,default=30000,help="Per company, minimum 1000")
    parser.add_argument("--preview",action="store_true",help="Publish synthetic summaries for the local demo build")
    args=parser.parse_args()
    if args.invoices<1000:
        parser.error("Choose at least 1000 documents per company.")
    run(args)
