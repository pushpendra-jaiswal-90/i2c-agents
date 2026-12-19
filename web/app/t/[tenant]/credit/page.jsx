"use client";

import { useState } from "react";
import { useParams } from "next/navigation";
import { Target } from "@/lib/api";
import { ErrorNote, Kpi, Loading, useLoad } from "@/components/ui";
import { Act, Can, Empty, Status, money } from "@/components/target";

/** Credit limit reviews: the agent proposes a new limit with a memo and its drivers (payment history, exposure, bureau).
  * A credit manager approves, edits or rejects. A bureau report can only make the band worse, never better. */
export default function Credit() {
  const { tenant } = useParams();
  const [status, setStatus] = useState("proposed");
  const c = useLoad(() => Target.credit(tenant, status || undefined), [tenant, status]);
  const b = useLoad(() => Target.bureau(tenant), [tenant]);
  const [edit, setEdit] = useState({});
  const rows = c.data || [];
  const reports = b.data || [];
  return (
    <div className="page">
      <div className="page-head"><div>
        <h1>Credit reviews</h1>
        <p className="muted">Proposed limits with the reasons behind them. Nothing changes until a credit manager approves.</p>
      </div>
        <Can perm="credit.manage"><Act label="Review all customers" kind="primary" run={() => Target.proposeCredit(tenant)} after={c.reload} /></Can>
      </div>
      <ErrorNote error={c.error || b.error} />
      <div className="kpis">
        <Kpi label="Waiting for a decision">{rows.filter((x) => x.status === "proposed").length}</Kpi>
        <Kpi label="Bureau reports">{reports.length}</Kpi>
        <Kpi label="With recent defaults">{reports.filter((r) => r.defaults12m > 0).length}</Kpi>
      </div>
      <div className="chips">{["proposed", "approved", "rejected", ""].map((s) => (
        <button key={s} className={status === s ? "chip active" : "chip"} onClick={() => setStatus(s)}>{s || "all"}</button>))}</div>
      {!c.data ? <Loading /> : rows.length === 0 ? <Empty>No credit reviews here. Run a review to propose limits.</Empty> : rows.map((x) => (
        <div key={x.id} className="card">
          <div className="row spread">
            <strong>{x.customer}</strong>
            <span>{money(x.currentCents, x.currency)} → <strong>{money(x.proposedCents, x.currency)}</strong> <Status value={x.status} /></span>
          </div>
          <p>{x.memo}</p>
          {Array.isArray(x.drivers) && x.drivers.length > 0 && <ul className="muted">{x.drivers.map((d, i) => <li key={i}>{String(d)}</li>)}</ul>}
          {x.decidedBy && <p className="muted">Decided by {x.decidedBy}</p>}
          {x.status === "proposed" && (
            <Can perm="credit.manage">
              <div className="row">
                <label>Limit ({x.currency}) <input type="number" min="0" step="1000" value={edit[x.id] ?? x.proposedCents / 100}
                  onChange={(e) => setEdit({ ...edit, [x.id]: e.target.value })} /></label>
                <Act label="Approve" kind="primary" run={() => Target.decideCredit(tenant, String(x.id), "approve", edit[x.id] !== undefined ? Math.round(Number(edit[x.id]) * 100) : undefined)} after={c.reload} />
                <Act label="Reject" run={() => Target.decideCredit(tenant, String(x.id), "reject", undefined)} after={c.reload} />
              </div>
            </Can>
          )}
        </div>
      ))}
      <section className="panel">
        <h2>Bureau reports</h2>
        {!b.data ? <Loading /> : reports.length === 0 ? <Empty>No bureau feed loaded. Set up a bureau connector under Integrations.</Empty> : (
          <table>
            <thead><tr><th>Customer</th><th>Bureau</th><th className="n">Score</th><th>Rating</th><th className="n">Defaults (12 months)</th><th>Report date</th></tr></thead>
            <tbody>{reports.map((r, i) => (
              <tr key={i}><td>{r.customerId}</td><td>{r.bureau}</td><td className="n">{r.score}</td><td>{r.rating}</td>
                <td className="n">{r.defaults12m > 0 ? <span className="badge bad">{r.defaults12m}</span> : 0}</td><td>{r.reportDate}</td></tr>))}</tbody>
          </table>
        )}
      </section>
    </div>
  );
}
