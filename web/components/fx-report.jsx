"use client";
import { useState } from "react";
import { useLoad, Kpi, ErrorNote, Loading } from "./ui";

export function useDemoFx(tenant, ap, enabled) {
  const [chosen, choose] = useState("");
  const state = useLoad(async () => {
    if (!enabled) return null;
    const response = await fetch("/api/t/"+encodeURIComponent(tenant)+"/demo-fx/"+(ap?"ap":"ar"), {cache:"no-store"});
    if (!response.ok) throw new Error("No currency snapshot is available for this company.");
    return response.json();
  }, [tenant,ap,enabled]);
  const data=state.data;
  const reporting=chosen || data?.base;
  const rows=data?.portfolio.filter(r=>r.reporting===reporting) || [];
  const units=["INR","USD","EUR","GBP","AED"];
  const selector=data && <label>Reporting <select aria-label="Reporting currency" value={reporting} onChange={e=>choose(e.target.value)}>
    {units.map(c=><option key={c}>{c}</option>)}
  </select></label>;
  const rate=currency=>rows.find(r=>r.currency===currency)?.closing_rate;
  function convert(amount,currency) {
    const ppm=rate(currency);
    if (!ppm || !Number.isSafeInteger(amount)) return null;
    return Math.sign(amount)*Number((BigInt(Math.abs(amount))*BigInt(ppm)+500000n)/1000000n);
  }
  return {...state,reporting,selector,rows,convert};
}

export function formatFx(minor,currency) {
  if(minor==null) return "—";
  return currency+" "+(minor/100).toLocaleString(currency==="INR"?"en-IN":"en-US",{minimumFractionDigits:2,maximumFractionDigits:2});
}

export function LedgerEstimate({fx,list}) {
  if(!fx.data || !list?.length) return null;
  const amounts=list.map(r=>fx.convert(r.cents,r.currency));
  return <div className="fx-estimate">
    <span>Open · reporting <b>{amounts.includes(null)?"Rate unavailable":formatFx(amounts.reduce((a,b)=>a+b,0),fx.reporting)}</b></span>
    <small className="muted">Indicative · synthetic closing rates · {fx.data.date}</small>
    {fx.selector}
  </div>;
}

export function FxReport({fx,ap=false}) {
  const [original,setOriginal]=useState("");
  if(fx.error) return <ErrorNote error={fx.error}/>;
  if(!fx.data) return <Loading/>;
  const {data,reporting}=fx;
  const rows=fx.rows.filter(r=>!original || original===r.currency);
  const sum=k=>rows.reduce((n,r)=>n+r[k],0);
  const report=n=>formatFx(n,reporting);
  const gain=n=><td className="n" style={{color:n<0?"var(--bad)":n>0?"var(--good)":undefined}}>{report(n)}</td>;
  return <section className="fx-board" aria-label="Currency analysis">
    <div className="fx-estimate">
      <span><b>DuckDB · Synthetic portfolio</b> · {data.date} · {sum("documents").toLocaleString()} {ap?"bills":"invoices"}</span>
      <label>Original <select aria-label="Original currency" value={original} onChange={e=>setOriginal(e.target.value)}>
        <option value="">All</option>{fx.rows.map(r=><option key={r.currency}>{r.currency}</option>)}
      </select></label>
      {fx.selector}
    </div>
    <div className="kpis">
      <Kpi label={ap?"Open payables":"Open receivables"}>{report(sum("open_reporting"))}</Kpi>
      <Kpi label={ap?"Net paid":"Net received"}>{report(sum("net_cash"))}</Kpi>
      <Kpi label="Overdue">{report(sum("overdue"))}</Kpi>
      <Kpi label="Partially paid">{sum("partial_count").toLocaleString()}</Kpi>
    </div>
    <section className="desk">
      <h2>Currency exposure</h2>
      <p className="muted">Each rate converts one original unit to {reporting}. Positive FX is a gain. Negative FX is a loss.</p>
      <table aria-label="Currency exposure"><thead><tr><th>Original</th><th className="n">Partial</th><th className="n">Open · original</th><th className="n">Rate</th><th className="n">Open · {reporting}</th><th className="n">Realized FX</th><th className="n">Unrealized FX</th></tr></thead>
        <tbody>{rows.map(r=><tr key={r.currency}>
          <td>{r.currency}</td><td className="n">{r.partial_count}</td><td className="n">{formatFx(r.open_minor,r.currency)}</td>
          <td className="n">{(r.closing_rate/1e6).toFixed(6)}</td><td className="n">{report(r.open_reporting)}</td>{gain(r.realized)}{gain(r.unrealized)}
        </tr>)}</tbody>
        <tfoot><tr><th colSpan={4}>Total · {reporting}</th><th className="n">{report(sum("open_reporting"))}</th>{gain(sum("realized"))}{gain(sum("unrealized"))}</tr></tfoot>
      </table>
    </section>
    <section className="desk">
      <h2>Partially paid examples</h2>
      <p className="muted">One document per currency. Cash uses the settlement rate. The remaining balance uses the closing rate.</p>
      <table aria-label="Partial payments"><thead><tr><th>Reference</th><th>Issued</th><th className="n">Original</th><th className="n">Applied</th><th className="n">Open</th><th className="n">Cash · {reporting}</th><th className="n">Open · {reporting}</th></tr></thead>
        <tbody>{data.examples.filter(r=>r.reporting===reporting && (!original||r.currency===original)).map(r=><tr key={r.invoice_id}>
          <td>{r.invoice_id}</td><td>{r.issued}</td>{["face_minor","paid_minor","open_minor"].map(k=><td className="n" key={k}>{formatFx(r[k],r.currency)}</td>)}
          <td className="n">{report(r.net_cash)}</td><td className="n">{report(r.open_reporting)}</td>
        </tr>)}</tbody>
      </table>
    </section>
  </section>;
}
