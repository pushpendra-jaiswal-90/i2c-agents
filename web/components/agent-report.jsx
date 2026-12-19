"use client";

import { useParams } from "next/navigation";
import { useWorkspace } from "./workspace";
import { ErrorNote, Kpi, Loading } from "./ui";
import { formatFx, useDemoFx } from "./fx-report";

const pct = x => x == null ? "—" : (100*x).toFixed(2)+"%";
const count = n => n.toLocaleString();
const total = values => values.reduce((a,b)=>a+b,0);
const week = (start,i) => new Date(Date.parse(start)+604800000*i).toISOString().slice(0,10);

export default function AgentReport({fx,ap=false}) {
  const {tenant}=useParams();
  const {modules=[],role}=useWorkspace();
  const both=modules.includes("ar") && modules.includes("ap") && !["partner","accounts_executive"].includes(role);
  // The other module is independently authorized before combining net flows.
  const other=useDemoFx(tenant,!ap,both);
  if(fx.error) return <ErrorNote error={fx.error}/>;
  if(!fx.data) return <Loading/>;
  const result=fx.data.shadow;
  if(!result) return <p>No replay available for this snapshot.</p>;
  const {matches:m,backtest:b,forecast:f,risk,screen}=result;
  const peer=both && other.data?.date===fx.data.date && other.data?.base===fx.data.base && other.data?.shadow?.forecast;
  const net=peer && peer.start===f.start ? f.benchmark.map((v,i)=>(ap?-1:1)*(v-peer.benchmark[i])) : null;
  const money=n=>formatFx(n,fx.data.base);
  const rows=[["All positive payments",m],["With a reference",m.references],["Amount only",m.amountOnly],["Cross-currency subset",m.cross]];
  return <section className="agent-report fx-board" aria-label="Agent results">
    <div className="fx-estimate"><span><b>Shadow only · {ap?"AP":"AR"}</b> · Synthetic DuckDB replay through {fx.data.date}</span>
      <small>No posting, payment release or customer contact</small></div>
    <div className="kpis">
      <Kpi label="Match precision" hint={count(m.proposed-m.correct)+" incorrect proposals"}>{pct(m.precision)}</Kpi>
      <Kpi label="Coverage" hint={count(m.total-m.proposed)+" without a proposal"}>{pct(m.coverage)}</Kpi>
      <Kpi label="Weekly forecast error" hint="Existing engine · lower is better">{pct(b.wape)}</Kpi>
      <Kpi label="Benchmark error" hint="Historical payment patterns">{pct(b.benchmarkWape)}</Kpi>
    </div>
    <section className="desk">
      <h2>{ap?"Payment reconciliation":"Cash application"}</h2>
      <p className="muted">Precision requires the correct document and exact amount. Coverage excludes {count(m.reversals)} reversals. All amount-only proposals need review.</p>
      <table aria-label="Match quality"><thead><tr><th>Evidence</th><th className="n">Proposed</th><th className="n">Incorrect</th><th className="n">Precision</th><th className="n">95% lower bound</th></tr></thead>
        <tbody>{rows.map(([label,r])=><tr key={label}><td>{label}</td><td className="n">{count(r.proposed)}</td><td className="n">{count(r.proposed-r.correct)}</td><td className="n">{pct(r.precision)}</td><td className="n">{pct(r.lower95)}</td></tr>)}</tbody>
      </table>
      <p>{count(m.cross.proposed)} of {count(m.cross.total)} cross-currency movements had a proposal. The remaining {count(m.cross.total-m.cross.proposed)} need investigation.</p>
      <details><summary>Review reasons</summary>{Object.entries(m.holds).map(([reason,n])=><p key={reason}>{reason} · {count(n)}</p>)}</details>
    </section>
    <section className="desk">
      <h2>{ap?"Supplier payments":"Expected collections"} · 13 weeks</h2>
      <p>Backtest from {b.start} to {b.end} · {count(b.documents)} open documents · actual {money(total(b.actual))}</p>
      <p className="muted">Weekly error is the sum of absolute differences divided by total absolute actual cash. The benchmark uses four earlier periods grouped by age and payment status. Both estimates exclude new invoices.</p>
      <details><summary>Compare weekly results</summary>
        <table><thead><tr><th>Week of</th><th className="n">Actual</th><th className="n">Engine</th><th className="n">Benchmark</th></tr></thead>
        <tbody>{b.actual.map((v,i)=><tr key={i}><td>{week(b.start,i)}</td><td className="n">{money(v)}</td><td className="n">{money(b.expected[i])}</td><td className="n">{money(b.benchmark[i])}</td></tr>)}</tbody></table>
        {b.uncovered>0 && <p>No historical cohort for {money(b.uncovered)}. The benchmark counts this as zero.</p>}
      </details>
      <h3>Forward estimates · {f.start} to {f.end}</h3>
      <p>Engine {money(total(f.expected))} · Benchmark {money(total(f.benchmark))}</p>
      {net && <p>Combined benchmark net flow {money(total(net))} · {net.filter(n=>n<0).length} weeks with outflows above inflows.</p>}
      <details><summary>Weekly estimates in {fx.data.base}</summary>
        <table><thead><tr><th>Week of</th><th className="n">Engine</th><th className="n">Benchmark</th>{net && <th className="n">Net AR less AP · benchmark</th>}</tr></thead>
        <tbody>{f.expected.map((v,i)=><tr key={i}><td>{week(f.start,i)}</td><td className="n">{money(v)}</td><td className="n">{money(f.benchmark[i])}</td>{net && <td className="n">{money(net[i])}</td>}</tr>)}</tbody></table>
        {f.uncovered>0 && <p>Uncovered benchmark balance {money(f.uncovered)}</p>}
      </details>
    </section>
    {risk && <section className="desk">
      <h2>Customer risk · next invoice</h2>
      <p>Ranking AUC <b>{risk.auc?.toFixed(3) ?? "—"}</b> · {risk.late} of {risk.evaluated} customers still owed money 14 days after the next due date.</p>
      <p className="muted">An AUC of 0.5 is chance performance. Of {risk.flagged} customers flagged high risk, {risk.trueFlags} paid late or still owed money. Keep credit decisions under human review.</p>
    </section>}
    <section className="desk"><h2>{ap?"Treasury":"Receivables"} review</h2>
      <p className="muted">Screened by due date only. Funding eligibility, pricing and bank details remain unverified.</p>
      <table><thead><tr><th>Review queue</th><th className="n">Documents</th><th className="n">Exposure</th><th>Largest reference</th></tr></thead>
      <tbody>{Object.entries(screen.queues).map(([q,r])=><tr key={q}><td>{q}</td><td className="n">{count(r.count)}</td><td className="n">{money(r.value)}</td><td>{r.largest}</td></tr>)}</tbody></table>
    </section>
  </section>;
}
