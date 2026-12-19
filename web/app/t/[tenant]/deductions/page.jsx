"use client";

import { useState } from "react";
import { useParams } from "next/navigation";
import { Target } from "@/lib/api";
import { Drawer, ErrorNote, Kpi, Loading, useLoad } from "@/components/ui";
import { Act, Can, Empty, Status, money, pct, words } from "@/components/target";

/** Deductions: what customers took off their payments, researched for validity and the chance of recovery, with a
  * draft dispute letter checked against the ledger. The analyst decides; write-offs above the ceiling need a manager. */
export default function Deductions() {
  const { tenant } = useParams();
  const [status, setStatus] = useState("");
  const d = useLoad(() => Target.deductions(tenant, status || undefined), [tenant, status]);
  const [open, setOpen] = useState(null);
  const rows = d.data || [];
  const sum = (f) => rows.filter(f).reduce((a, x) => a + x.amountCents, 0);
  const ccy = rows[0] ? rows[0].currency : "INR";
  return (
    <div className="page">
      <div className="page-head"><div>
        <h1>Deductions</h1>
        <p className="muted">Short payments with a reason: promotions, damages, shortages, pricing, TDS. Earned discounts are accepted on their own;
          everything else is researched and waits for an analyst.</p>
      </div>
        <Can perm="deductions.work"><Act label="Research new deductions" kind="primary" run={() => Target.runDeductions(tenant)} after={d.reload} /></Can>
      </div>
      <ErrorNote error={d.error} />
      <div className="kpis">
        <Kpi label="Open">{money(sum((x) => x.status === "open"), ccy)}</Kpi>
        <Kpi label="Disputed">{money(sum((x) => x.status === "disputed"), ccy)}</Kpi>
        <Kpi label="Recovered">{money(sum((x) => x.status === "recovered"), ccy)}</Kpi>
      </div>
      <div className="chips">{["", "open", "disputed", "accepted", "recovered"].map((s) => (
        <button key={s} className={status === s ? "chip active" : "chip"} onClick={() => setStatus(s)}>{s ? words(s) : "all"}</button>))}</div>
      {!d.data ? <Loading /> : rows.length === 0 ? <Empty>No deductions.</Empty> : (
        <table>
          <thead><tr><th>Customer</th><th>Invoice</th><th className="n">Amount</th><th>Reason</th><th>Category</th><th>Validity</th><th className="n">Recovery</th><th>Status</th></tr></thead>
          <tbody>{rows.map((x) => (
            <tr key={x.id} className="clickable" onClick={() => setOpen(x)}>
              <td>{x.customer}</td><td>{x.invoiceId}</td><td className="n">{money(x.amountCents, x.currency)}</td><td>{x.reasonCode}</td>
              <td>{words(x.category) || "-"}</td><td>{words(x.validity) || "-"}</td><td className="n">{x.category ? pct(x.recovery, 0) : "-"}</td><td><Status value={x.status} /></td>
            </tr>))}</tbody>
        </table>
      )}
      {open && (
        <Drawer title={`${open.customer} · ${money(open.amountCents, open.currency)}`} onClose={() => setOpen(null)}>
          <p>{open.reasonCode} on {open.invoiceId}, payment {open.paymentRef}. <Status value={open.status} /></p>
          {open.findings.length > 0 && <><h3>Research</h3><ul>{open.findings.map((f, i) => <li key={i}>{typeof f === "string" ? f : JSON.stringify(f)}</li>)}</ul></>}
          {open.letter && <><h3>Draft dispute letter</h3><pre className="letter">{open.letter}</pre></>}
          <Can perm="deductions.work">
            <div className="row">
              {open.status === "open" && <>
                <Act label="Dispute" kind="primary" run={() => Target.deductionAction(tenant, String(open.id), "dispute", undefined)} after={() => { d.reload(); setOpen(null); }} />
                <Act label="Accept (write off)" run={() => Target.deductionAction(tenant, String(open.id), "accept", undefined)} after={() => { d.reload(); setOpen(null); }} />
              </>}
              {open.status === "disputed" && <Act label="Mark recovered" run={() => Target.deductionAction(tenant, String(open.id), "recovered", undefined)} after={() => { d.reload(); setOpen(null); }} />}
              {open.status !== "open" && <Act label="Reopen" run={() => Target.deductionAction(tenant, String(open.id), "reopen", undefined)} after={() => { d.reload(); setOpen(null); }} />}
            </div>
          </Can>
        </Drawer>
      )}
    </div>
  );
}
