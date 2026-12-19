"""Offline point-in-time replay against synthetic DuckDB snapshots. No posting interface."""
from collections import defaultdict, Counter
from datetime import timedelta
from itertools import groupby
from pathlib import Path
from statistics import mean
import hashlib
import json
import math
import subprocess

import duckdb
import pyarrow as pa
import pyarrow.parquet as pq

from warehouse import AS_OF, FIRMS, OUT, ROOT, convert

BINARY = ROOT.parent / "rust/compute-mcp/target/debug/examples/shadow"
DEST = OUT.parent / "shadow"
HORIZON = 91
START = AS_OF - timedelta(days=HORIZON-1)


def engine(task, payload):
    # Closed set of compute-only operations. No shell, network clients or inherited secrets.
    result = subprocess.run([BINARY], input=json.dumps({task:payload})+"\n", text=True,
                            capture_output=True, env={}, timeout=120)
    if result.returncode:
        raise RuntimeError(result.stderr[:500])
    return json.loads(result.stdout)


def ratio(a,b):
    return a/b if b else None


def lower(k,n):
    if not n:
        return None
    z=1.959964
    p=k/n
    return (p+z*z/(2*n)-z*math.sqrt(p*(1-p)/n+z*z/(4*n*n)))/(1+z*z/n)


def evidence(remark, amount, bank, day, party, items, rates):
    # Inputs exclude invoice currency, native amount and allocation from the bank label.
    if amount<=0:
        return None,"reversal"
    if remark:
        if remark not in items:
            return None,"invalid reference"
        ccy,balance=items[remark]
        ppm=rates.get((day,ccy,bank))
        if not ppm:
            return None,"missing rate"
        # Only infer principal if exactly one positive minor-unit amount maps to this settlement.
        lo=max(1,(amount*1000000-500000+ppm-1)//ppm)
        hi=min(balance,(amount*1000000+499999)//ppm)
        if lo!=hi:
            return None,"ambiguous FX" if lo<hi else "amount conflict"
        native=lo
        kind="FX reference" if ccy!=bank else "reference"
        candidates={remark:(ccy,balance)}
    else:
        # No memo: require a unique exact whole-balance explanation across currencies.
        choices=[i for i,(c,b) in items.items() if (day,c,bank) in rates and convert(b,rates[day,c,bank])==amount]
        if len(choices)!=1:
            return None,"ambiguous amount" if choices else "no exact amount"
        inv=choices[0]
        ccy,native=items[inv]
        if ccy!=bank:
            return None,"FX without reference"
        candidates={inv:items[inv]}
        kind="amount only"
    request=dict(amount=native,currency=ccy,narrative=remark or "",
                 open=[dict(invoice_id=i,customer_id=party,currency=c,open_cents=b) for i,(c,b) in candidates.items()])
    return request,kind


def replay(db,tenant,side,rates):
    # Prior-day independently settled allocations reconstruct the opening book.
    # Today's labels are applied only AFTER fixing all today's proposals.
    incoming=db.execute("""SELECT issue_date,invoice_id,party_id,currency,face_minor
                        FROM invoices WHERE tenant_id=? AND side=? ORDER BY issue_date,invoice_id""",[tenant,side]).fetchall()
    events=db.execute("""SELECT value_date,payment_id,party_id,settlement_currency,settlement_minor,remarks
                        FROM payments WHERE tenant_id=? AND side=? ORDER BY value_date,payment_id""",[tenant,side]).fetchall()
    labels=dict(db.execute("""SELECT p.payment_id,row(a.invoice_id,p.currency,p.cash_minor)
                FROM payments p JOIN allocations a USING(tenant_id,payment_id)
                WHERE tenant_id=? AND side=?""",[tenant,side]).fetchall())
    outstanding=defaultdict(dict)
    j=0
    fixed=[]
    batch=[]
    for day,group in groupby(events,lambda e:e[0]):
        while j<len(incoming) and incoming[j][0]<=day:
            _,inv,party,ccy,face=incoming[j]
            outstanding[party][inv]=(ccy,face)
            j+=1
        daily=list(group)
        for _,pid,party,bank,amount,remark in daily:
            req,reason=evidence(remark,amount,bank,day,party,outstanding[party],rates)
            fixed.append((pid,day,bank,reason,len(batch) if req else None))
            if req:
                batch.append(req)
        for _,pid,party,*_ in daily:
            inv,c,paid=labels[pid]
            old=outstanding[party].get(inv,(c,0))[1]
            left=old-paid
            if left<0:
                raise ValueError("Invalid historical balance")
            if left:
                outstanding[party][inv]=(c,left)
            else:
                outstanding[party].pop(inv,None)
    results=[]
    for i in range(0,len(batch),3000):
        results.extend(engine("match",batch[i:i+3000]))
    records=[]
    for pid,day,bank,kind,index in fixed:
        inv,c,paid=labels[pid]
        proposed=None
        applied=0
        score=None
        if index is not None:
            m=results[index]
            score=m["confidence"]
            if not m["held"] and not m["deductions"] and len(m["apps"])==1:
                proposed,applied=m["apps"][0]
        records.append(dict(tenant=tenant,side=side,payment_id=pid,value_date=day,
            evidence=kind,proposed_invoice=proposed,applied_minor=applied,rule_score=score,
            actual_invoice=inv,actual_minor=paid,settlement_currency=bank,original_currency=c,
            correct=proposed==inv and paid==applied,cross_currency=c!=bank,
            reference_backed=bool(proposed and kind in ("reference","FX reference")),
            decision="shadow" if proposed else "review"))
    positive=[r for r in records if r["actual_minor"]>0]
    def measure(cohort):
        n=sum(bool(r["proposed_invoice"]) for r in cohort)
        k=sum(r["correct"] for r in cohort)
        return dict(total=len(cohort),proposed=n,correct=k,precision=ratio(k,n),
                    coverage=ratio(n,len(cohort)),lower95=lower(k,n))
    report=measure(positive)
    report["cross"]=measure([r for r in positive if r["cross_currency"]])
    report["references"]=measure([r for r in positive if r["reference_backed"]])
    report["amountOnly"]=measure([r for r in positive if r["evidence"]=="amount only"])
    report["reversals"]=len(records)-len(positive)
    report["holds"]=dict(Counter(r["evidence"] for r in records if not r["proposed_invoice"]))
    return records,report


def book(db,tenant,side,cut):
    return db.execute("""WITH settled AS (
      SELECT a.invoice_id,sum(p.cash_minor) paid,max(p.value_date) last_paid
      FROM payments p JOIN allocations a USING(tenant_id,payment_id)
      WHERE p.tenant_id=? AND p.side=? AND p.value_date<? GROUP BY a.invoice_id)
      SELECT i.invoice_id,i.party_id,i.currency,i.issue_date,i.due_date,i.face_minor,
             i.face_minor-coalesce(s.paid,0),s.last_paid
      FROM invoices i LEFT JOIN settled s USING(invoice_id)
      WHERE i.tenant_id=? AND i.side=? AND i.issue_date<? ORDER BY i.invoice_id""",
      [tenant,side,cut,tenant,side,cut]).fetchall()


def risk_features(rows,cut,base,rates):
    groups=defaultdict(list)
    for row in rows:
        groups[row[1]].append(row)
    features=[]
    for party,items in groups.items():
        recent,prior,late=[],[],[]
        exposure=Counter()
        for _,_,c,issued,due,face,balance,last in items:
            amount=convert(balance,rates[cut-timedelta(days=1),c,base])
            age=(cut-due).days
            for threshold in (-10000,0,60,90):
                if age>threshold:
                    exposure[threshold]+=amount
            if not balance and last and (cut-last).days<=365:
                if (cut-last).days<=90:
                    recent.append((last-issued).days)
                    late.append(max(0,(last-due).days))
                else:
                    prior.append((last-issued).days)
        features.append(dict(customer_id=party,currency=base,orders_12m=0,monthly_orders_cents=[0]*12,
            invoices_12m=sum((cut-i[3]).days<=365 for i in items),deductions_12m=0,
            deductions_12m_cents=0,pending_orders_cents=0,open_cents=exposure[-10000],
            overdue_cents=exposure[0],overdue_60_cents=exposure[60],overdue_90_cents=exposure[90],
            avg_days_to_pay_recent=mean(recent) if recent else None,
            avg_days_to_pay_prior=mean(prior) if prior else None,avg_days_late_recent=mean(late) if late else None))
    return features


def credit(db,tenant,base,cut,rates):
    rows=book(db,tenant,"AR",cut)
    scores=engine("risk",risk_features(rows,cut,base,rates))
    # First invoice after cutoff, observed at due date + 14 days. Exclude censored outcomes.
    targets=dict(db.execute("""WITH first_bill AS (
      SELECT * FROM invoices WHERE tenant_id=? AND side='AR' AND issue_date>=?
      QUALIFY row_number() OVER(PARTITION BY party_id ORDER BY issue_date,invoice_id)=1)
      SELECT f.party_id,coalesce(sum(p.cash_minor) FILTER(WHERE p.value_date<=f.due_date+14),0)<f.face_minor
      FROM first_bill f LEFT JOIN allocations a USING(tenant_id,invoice_id)
      LEFT JOIN payments p ON p.tenant_id=f.tenant_id AND p.payment_id=a.payment_id
      WHERE f.due_date+14<=? GROUP BY f.party_id,f.face_minor""",[tenant,cut,AS_OF]).fetchall())
    pairs=[(r["credit_score"],targets[r["customer_id"]]) for r in scores if r["customer_id"] in targets]
    pos=[s for s,y in pairs if y]
    neg=[s for s,y in pairs if not y]
    auc=ratio(sum((p>n)+.5*(p==n) for p in pos for n in neg),len(pos)*len(neg))
    return dict(evaluated=len(pairs),late=len(pos),auc=auc,
                flagged=sum(s>=.55 for s,y in pairs),trueFlags=sum(s>=.55 and y for s,y in pairs)),scores


def curve(db,tenant,side,cut,base,rates,opening):
    """Benchmark from four non-overlapping historical windows ending before cut."""
    def bucket(due,start):
        return max(-10,min(13,(start-due).days//7))
    weights=Counter()
    received=defaultdict(lambda:[0]*13)
    for period in range(1,5):
        start=cut-timedelta(days=period*91)
        quote=start-timedelta(days=1)
        eligible={}
        for inv,_,c,_,due,face,balance,_ in book(db,tenant,side,start):
            if balance:
                key=(bucket(due,start),balance<face)
                eligible[inv]=key
                weights[key]+=convert(balance,rates[quote,c,base])
        rows=db.execute("""SELECT a.invoice_id,p.value_date,p.cash_minor,p.currency
              FROM payments p JOIN allocations a USING(tenant_id,payment_id)
              WHERE p.tenant_id=? AND p.side=? AND p.value_date>=? AND p.value_date<?""",
              [tenant,side,start,start+timedelta(days=91)]).fetchall()
        for inv,d,v,c in rows:
            if inv in eligible:
                received[eligible[inv]][(d-start).days//7]+=convert(v,rates[quote,c,base])
    current=Counter()
    for _,_,c,_,due,face,balance,_ in opening:
        if balance:
            key=(bucket(due,cut),balance<face)
            current[key]+=convert(balance,rates[cut-timedelta(days=1),c,base])
    # Keep unsupported buckets at zero, report uncovered value separately.
    return [round(sum(v*received[k][w]/weights[k] for k,v in current.items() if weights[k]))
            for w in range(13)], sum(v for k,v in current.items() if not weights[k])


def forecast(db,tenant,side,cut,base,rates,backtest):
    # Constant start-of-window FX isolates timing error from rate changes.
    opening=book(db,tenant,side,cut)
    quote=cut-timedelta(days=1)
    history,items=[],[]
    ids=set()
    for inv,party,c,issued,due,face,balance,last in opening:
        if balance:
            ids.add(inv)
            items.append(dict(invoice_id=inv,customer_id=party,due_date=str(due),
                              open_cents=convert(balance,rates[quote,c,base])))
        elif (cut-last).days<=540:
            history.append(dict(customer_id=party,due_date=str(due),paid_date=str(last)))
    weeks=engine("forecast",dict(as_of=str(cut),history=history,open=items,weeks=13))
    prediction=[w["expected_cents"] for w in weeks]
    report=dict(start=str(cut),end=str(cut+timedelta(days=90)),documents=len(items),expected=prediction)
    baseline,uncovered=curve(db,tenant,side,cut,base,rates,opening)
    report.update(benchmark=baseline,uncovered=uncovered)
    if backtest:
        actual=[0]*13
        rows=db.execute("""SELECT a.invoice_id,p.value_date,p.cash_minor,p.currency
              FROM payments p JOIN allocations a USING(tenant_id,payment_id)
              WHERE p.tenant_id=? AND p.side=? AND p.value_date BETWEEN ? AND ?""",
              [tenant,side,cut,AS_OF]).fetchall()
        for inv,d,v,c in rows:
            if inv in ids:
                actual[(d-cut).days//7]+=convert(v,rates[quote,c,base])
        report.update(actual=actual,
                      benchmarkWape=ratio(sum(abs(a-b) for a,b in zip(baseline,actual)),sum(map(abs,actual))),
                      wape=ratio(sum(abs(a-b) for a,b in zip(prediction,actual)),sum(map(abs,actual))),
                      bias=ratio(sum(prediction)-sum(actual),sum(actual)))
    return report


def exposure(db,tenant,side,base):
    # Independent review queues, no pricing, payment instructions or inferred eligibility.
    sql="""SELECT invoice_id,party_id,currency,open_minor,open_reporting,age_days,due_date,
                  CASE WHEN age_days>0 THEN 'overdue review'
                       WHEN side='AR' THEN 'receivable funding review'
                       WHEN age_days>=-7 THEN 'payment due within week'
                       ELSE 'early payment review' END AS queue
           FROM fx_items WHERE tenant_id=? AND side=? AND reporting=? AND open_minor>0
           ORDER BY open_reporting DESC,invoice_id"""
    result=db.execute(sql,[tenant,side,base])
    columns=[v[0] for v in result.description]
    rows=[dict(zip(columns,r)) for r in result.fetchall()]
    queues={}
    currencies=Counter()
    for r in rows:
        currencies[r["currency"]]+=r["open_reporting"]
        q=queues.setdefault(r["queue"],dict(count=0,value=0,largest=r["invoice_id"]))
        q["count"]+=1
        q["value"]+=r["open_reporting"]
    return dict(queues=queues,exposure=dict(currencies)),rows


def run():
    DEST.mkdir(parents=True,exist_ok=True)
    snapshot=json.loads((OUT/"results.json").read_text())
    if snapshot["as_of"]!=str(AS_OF):
        raise ValueError("Unexpected snapshot date")
    # Match the web export exactly, rather than relying on date alone after a regeneration.
    compact = {f["tenant"]:dict(base=f["currency"],portfolio=f["portfolio"],examples=f["examples"]) for f in snapshot["firms"]}
    payload=json.dumps(dict(date=str(AS_OF),firms=compact),separators=(",",":")).encode()
    output=dict(mode="shadow",asOf=str(AS_OF),snapshot=hashlib.sha256(payload).hexdigest(),firms={})
    for tenant,base,_ in FIRMS:
        folder=DEST/tenant
        folder.mkdir(exist_ok=True)
        path=OUT/tenant/"finance.duckdb"
        with duckdb.connect(str(path),read_only=True,config={"enable_external_access":False}) as db:
            if db.execute("SELECT DISTINCT tenant_id,as_of_date FROM invoices").fetchall()!=[(tenant,AS_OF)]:
                raise ValueError("Unexpected company or snapshot")
            for entry in compact[tenant]["portfolio"]:
                row=db.execute("SELECT documents,open_reporting,net_cash FROM fx_portfolio WHERE side=? AND currency=? AND reporting=?",
                               [entry["side"],entry["currency"],entry["reporting"]]).fetchone()
                if row!=(entry["documents"],entry["open_reporting"],entry["net_cash"]):
                    raise ValueError("Mismatched DuckDB file and dashboard")
            rates={(d,c,r):v for d,c,r,v in db.execute("SELECT rate_date,currency,reporting,rate_ppm FROM fx_rates WHERE tenant_id=?",[tenant]).fetchall()}
            firm=dict(base=base)
            for side in ("AR","AP"):
                records,matches=replay(db,tenant,side,rates)
                pq.write_table(pa.Table.from_pylist(records),folder/(side+"-matches.parquet"))
                back=forecast(db,tenant,side,START,base,rates,True)
                future=forecast(db,tenant,side,AS_OF+timedelta(days=1),base,rates,False)
                screen,queue=exposure(db,tenant,side,base)
                pq.write_table(pa.Table.from_pylist(queue),folder/(side+"-review.parquet"))
                firm[side]=dict(matches=matches,backtest=back,forecast=future,screen=screen)
                print(tenant,side,len(records),"movements",round(matches["precision"],4),"precision",
                      round(matches["coverage"],4),"coverage",round(back["wape"],4),"weekly WAPE")
            metrics,prior=credit(db,tenant,base,START,rates)
            current=engine("risk",risk_features(book(db,tenant,"AR",AS_OF+timedelta(days=1)),
                                                 AS_OF+timedelta(days=1),base,rates))
            metrics["currentBands"]=dict(Counter(s["credit_band"] for s in current))
            firm["AR"]["risk"]=metrics
            (folder/"credit.json").write_text(json.dumps(dict(current=current,backtest=prior),indent=2))
            net=[ar-ap for ar,ap in zip(firm["AR"]["forecast"]["expected"],firm["AP"]["forecast"]["expected"])]
            alt=[ar-ap for ar,ap in zip(firm["AR"]["forecast"]["benchmark"],firm["AP"]["forecast"]["benchmark"])]
            firm["liquidity"]=dict(net=net,negativeWeeks=sum(n<0 for n in net),benchmark=alt)
            output["firms"][tenant]=firm
    payload=json.dumps(output,allow_nan=False,sort_keys=True)
    (DEST/"summary.json").write_text(payload)
    (ROOT.parent/"web/lib/demo-shadow.json").write_text(payload)


if __name__=="__main__":
    run()
