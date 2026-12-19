"use client";

import { useState } from "react";
import { useParams } from "next/navigation";
import Link from "next/link";
import { I2C } from "@/lib/api";
import { useWorkspace } from "./workspace";
import { FxReport, useDemoFx, LedgerEstimate, formatFx } from "./fx-report";
import AgentReport from "./agent-report";
import Attention from "./attention-view";
import Original from "./original";
import { Amounts, Badge, ErrorNote, Kpi, Loading, Money, useLoad } from "./ui";

const arViews = [["priority","Priorities","/attention"],["invoices","Invoices","/invoices"],["receipts","Receipts","/receipts"],["follow","Follow-ups","/collections"]];
const apViews = [["priority","Priorities","/ap/attention"],["bills","Bills","/payables"],["payments","Payments","/payables"]];

export default function ModuleHome({ap=false,source}) {
  const {tenant}=useParams();
  const base="/t/"+tenant;
  const {demo}=useWorkspace();
  const fx=useDemoFx(tenant,ap,!!demo);
  const showFx=demo && source==="fx";
  const agents=demo && source==="agents";
  const home=base+(ap?"/ap":"");
  const views=ap ? apViews : arViews;
  const [view,setView]=useState(views[0]);
  const {data:d,error}=useLoad(()=>I2C.summary(tenant),[tenant]);
  if(error) return <div className="page"><ErrorNote error={error}/></div>;
  if(!d) return <div className="page"><Loading/></div>;
  const count=st=>d.receipts.find(r=>r.status===st)?.n || 0;
  return <main className="page wide module-home">
    <div className="page-head">
      <div><h1>{ap?"Accounts payable":"Accounts receivable"}</h1>
        <p className="muted">{d.tenant.name} · {d.tenant.baseCurrency}</p>
      </div>
      {!showFx && !agents && <div className="actions">
        <Link href={base+(ap?"/ap/bank":"/bank")}>Bank files</Link>
        <Link className="button" href={base+(ap?"/payables":"/collections")}>{ap?"Review bills and runs":"Email and voice reminders"}</Link>
      </div>}
    </div>
    {demo && <nav className="fx-toggle" aria-label="Portfolio source">
      <Link aria-current={!showFx && !agents?"page":undefined} href={home}>Ledger</Link>
      <Link aria-current={showFx?"page":undefined} href={home+"?view=fx"}>Mixed currencies · DuckDB</Link>
      <Link aria-current={agents?"page":undefined} href={home+"?view=agents"}>Agents · Shadow</Link>
    </nav>}
    {agents ? <AgentReport fx={fx} ap={ap}/> : showFx ? <FxReport fx={fx} ap={ap}/> : <>
    <LedgerEstimate fx={fx} list={ap?d.payablesOpen:d.openReceivables}/>
    <div className="kpis">
      {ap ? <>
        <Kpi label="Open payables"><Amounts list={d.payablesOpen} short/></Kpi>
        <Kpi label="Bills open">{d.billsDue}</Kpi>
        <Kpi label="Payment runs">{d.paymentRuns.reduce((n,r)=>n+r.n,0)}</Kpi>
        <Kpi label="Tax withheld"><Amounts list={d.tdsPayable} short/></Kpi>
      </> : <>
        <Kpi label="Open receivables"><Amounts list={d.openReceivables} short/></Kpi>
        <Kpi label="Received"><Amounts list={d.receivedByCurrency} short/></Kpi>
        <Kpi label="Needs review"><Link href={base+"/receipts?status=needs_review"}>{count("needs_review")}</Link></Kpi>
        <Kpi label="Awaiting approval"><Link href={base+"/receipts?status=awaiting_approval"}>{count("awaiting_approval")}</Link></Kpi>
      </>}
    </div>
    <section className="desk" aria-label={ap?"Payables work":"Receivables work"}>
      <div className="desk-head">
        <div>{views.map(v=><button key={v[0]} aria-pressed={view===v} onClick={()=>setView(v)}>{v[1]}</button>)}</div>
        <Link href={base+view[2]}>{view[0]==="priority"?"All priorities":ap?"Manage bills and runs":view[0]==="follow"?"Review & contact":view[0]==="receipts"?"Apply cash":"All invoices"} →</Link>
      </div>
      {view[0]==="priority" ? <Attention ap={ap} compact/> : <Ledger key={view[0]} tenant={tenant} view={view[0]} fx={fx}/>}
    </section>
    {!ap && <details className="desk-extra"><summary>Receipts, deductions and tax</summary>
      <p>{d.receipts.reduce((n,r)=>n+r.n,0)} processed · {count("posted")} posted · {d.bankFiles} bank files</p>
      <p>Open deductions <Amounts list={d.deductionsOpen}/></p>
      <p>Tax withheld <Amounts list={d.tdsReceivable}/></p>
    </details>}
    </>}
  </main>;
}

async function loadRows(t,view) {
  if(view==="payments") return (await I2C.runs(t)).flatMap(r=>r.payments.map(p=>({
    id:p.paymentId, party:p.vendorName, detail:p.bankRef || p.rail, amount:p.amountCents, currency:p.currency, status:p.status, path:"/payables"
  })));
  if(view==="bills") return (await I2C.bills(t)).map(b=>({
    id:b.billId, party:b.vendorName, detail:b.dueDate, amount:b.openCents, currency:b.currency, status:b.status, path:"/payables"
  }));
  if(view==="receipts") return (await I2C.cases(t)).map(c=>({
    id:c.paymentRef, party:c.customerId || "Unknown payer", detail:c.rail, amount:c.amountCents, currency:c.currency, status:c.status, path:"/receipts?case="+encodeURIComponent(c.caseId)
  }));
  if(view==="follow") return (await I2C.collections(t,{q:"",status:"",offset:0})).rows.map(r=>({
    id:r.invoice, party:r.customerName, detail:r.due, amount:r.balance, currency:r.currency, status:r.status, path:"/collections?invoice="+encodeURIComponent(r.invoice)
  }));
  return (await I2C.invoices(t)).map(i=>({
    id:i.invoiceId, party:i.customerName, detail:i.dueDate, amount:i.openCents, currency:i.currency,
    status:i.openCents===0?"paid":i.openCents<i.amountCents?"partial":"open", path:"/customers/"+encodeURIComponent(i.customerId)
  }));
}

function Ledger({tenant,view,fx}) {
  const {data,error}=useLoad(()=>loadRows(tenant,view),[tenant,view]);
  const [query,search]=useState("");
  const [offset,setOffset]=useState(0);
  if(error) return <ErrorNote error={error}/>;
  if(!data) return <Loading/>;
  const rows=data.filter(r=>[r.id,r.party,r.detail,r.status].join(" ").toLowerCase().includes(query.trim().toLowerCase()));
  const cash=["receipts","payments"].includes(view);
  return <>
    <div className="desk-search">{fx.data && <small>Closing estimate · {fx.data.date}</small>}<input type="search" placeholder="Search these records" aria-label="Search these records" value={query} onChange={e=>{search(e.target.value);setOffset(0)}}/>
      <span className="muted">{rows.length ? (offset+1)+"–"+Math.min(rows.length,offset+10)+" of " : ""}{rows.length} {view==="follow"?"in this batch":"loaded"}</span>
      {rows.length>10 && <><button className="link" disabled={!offset} onClick={()=>setOffset(offset-10)}>Previous</button><button className="link" disabled={offset+10>=rows.length} onClick={()=>setOffset(offset+10)}>Next</button></>}
    </div>
    {!rows.length ? <p className="muted">{query?"No matching records.":"No records for this company yet."}</p> :
    <table><thead><tr><th>Reference</th><th>{["bills","payments"].includes(view)?"Supplier":"Customer"}</th><th>{cash?"Bank / rail":"Due"}</th><th className="n">{cash?"Amount":"Open"}</th>{fx.data && <th className="n">Reporting · {fx.reporting}</th>}<th>Status</th><th>File</th></tr></thead>
    <tbody>{rows.slice(offset,offset+10).map(r=><tr key={r.id}>
      <td><Link href={"/t/"+tenant+r.path}>{r.id}</Link></td><td>{r.party}</td><td>{r.detail || "—"}</td>
      <td className="n"><Money cents={r.amount} currency={r.currency}/></td>{fx.data && <td className="n">{formatFx(fx.convert(r.amount,r.currency),fx.reporting)}</td>}<td><Badge status={r.status}/></td>
      <td><Original kind={view==="follow"?"invoices":view} id={r.id}/></td>
    </tr>)}</tbody></table>}
  </>;
}
