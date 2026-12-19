"use client";

import Original from "@/components/original";

import { useState } from "react";
import { useParams } from "next/navigation";
import { I2C, Target } from "@/lib/api";
import { useWorkspace } from "@/components/workspace";
import { Drawer, ErrorNote, Kpi, Loading, useLoad } from "@/components/ui";
import { Act, Can, Empty, Status, money, pct, readFile, words } from "@/components/target";

/** Cash exceptions: payments the matcher could not settle (the exception reasoner and the match ranker propose, a
  * person adopts and confirms), cash held on account (re-apply or refund, with a second person for refunds), and
  * remittance advice read from PDFs and emails whose fields need a look. */
export default function Exceptions() {
  const { tenant } = useParams();
  const cases = useLoad(() => I2C.cases(tenant), [tenant]);
  const un = useLoad(() => Target.unapplied(tenant), [tenant]);
  const rem = useLoad(() => Target.remittances(tenant), [tenant]);
  const [open, setOpen] = useState(null);
  const review = (cases.data || []).filter((c) => c.status === "needs_review");
  const suggested = (cases.data || []).filter((c) => c.status === "suggested");

  return (
    <div className="page">
      <div className="page-head"><div>
        <h1>Cash exceptions</h1>
        <p className="muted">The investigator looks at each payment with read-only tools (eight at most), the match ranker scores the candidate
          invoices, and code checks any proposal against the ledger. Nothing posts until a person confirms it.</p>
      </div></div>
      <ErrorNote error={cases.error} />
      <div className="kpis">
        <Kpi label="To review">{review.length}</Kpi>
        <Kpi label="Proposed, to confirm">{suggested.length}</Kpi>
        <Kpi label="Held on account">{un.data ? un.data.balances.length : "-"}</Kpi>
        <Kpi label="Remittance fields to check">{rem.data ? rem.data.tasks.filter((x) => x.status === "open").length : "-"}</Kpi>
      </div>

      <h2>Payments to review</h2>
      {!cases.data ? <Loading /> : review.length + suggested.length === 0 ? <Empty>Nothing to review.</Empty> : (
        <table>
          <thead><tr><th>Payment</th><th>Customer</th><th className="n">Amount</th><th>Why</th><th>Status</th><th></th></tr></thead>
          <tbody>{[...review, ...suggested].map((c) => (
            <tr key={c.caseId} className="clickable" onClick={() => setOpen(c)}>
              <td>{c.paymentRef} · <Original kind="receipts" id={c.paymentRef} /></td><td>{c.customerId || "unknown payer"}</td><td className="n">{money(c.amountCents, c.currency)}</td>
              <td>{I2C.exceptionLabel(c.exceptionType)}</td><td><Status value={c.status} /></td><td><button className="link">Open</button></td>
            </tr>))}</tbody>
        </table>
      )}
      {open && <CaseDrawer tenant={tenant} c={open} onClose={() => setOpen(null)} after={() => { cases.reload(); un.reload(); }} />}

      <h2>Held on account</h2>
      {un.data && <Unapplied tenant={tenant} data={un.data} after={un.reload} />}

      <h2>Remittance advice (PDF and email)</h2>
      {rem.data && <Remittances tenant={tenant} data={rem.data} after={rem.reload} />}
    </div>
  );
}

function CaseDrawer({ tenant, c, onClose, after }) {
  const w = useWorkspace();
  const [inv, setInv] = useState(null);
  const controls = useLoad(() => Target.caseControls(tenant, c.caseId).catch(() => null), [c.caseId]);
  const p = inv && inv.proposal;
  return (
    <Drawer title={`${c.paymentRef} · ${money(c.amountCents, c.currency)}`} onClose={onClose}>
      <p>{I2C.exceptionLabel(c.exceptionType)}, confidence {pct(c.confidence, 0)}. <Status value={c.status} /></p>
      {controls.data && controls.data.trust && (
        <>
          <h3>Trust controls</h3>
          <ul className="plain">{(controls.data.trust.controls || []).map((x) => (
            <li key={x.control}><Status value={x.passed ? "approved" : "failed"} /> {words(x.control)} <span className="muted">{x.detail}</span></li>))}</ul>
        </>
      )}
      {c.status === "needs_review" && (
        <Can perm="cash.operate">
          <Act label="Investigate" kind="primary" run={async () => { const r = await Target.investigate(tenant, c.caseId); setInv(r); return { result: words(r.state) }; }} />
        </Can>
      )}
      {inv && (
        <>
          <h3>Investigation <span className="muted">({inv.steps} of {inv.max_steps} tool calls, read by {inv.read_by})</span></h3>
          {p ? (
            <>
              <p>{p.reason} <span className="muted">(confidence {pct(p.confidence, 0)})</span></p>
              <table><thead><tr><th>Invoice</th><th className="n">Apply</th><th className="n">Deduction</th><th>Reason</th></tr></thead>
                <tbody>{p.applications.map((a) => <tr key={a.invoice_id}><td>{a.invoice_id}</td><td className="n">{money(a.applied_cents, c.currency)}</td>
                  <td className="n">{money(a.deduction_cents, c.currency)}</td><td>{a.reason_code || ""}</td></tr>)}</tbody></table>
              {p.unapplied_cents > 0 && <p>On account: {money(p.unapplied_cents, c.currency)}</p>}
              <Can perm="cash.operate">
                <Act label="Adopt the proposal" kind="primary" run={async () => { await Target.adopt(tenant, c.caseId); return { result: "now a suggested match: confirm it to post" }; }} after={after} />
              </Can>
            </>
          ) : <p className="note">{inv.note}{inv.checks.length > 0 && <> Checks: {inv.checks.join("; ")}</>}</p>}
          <details><summary>What it looked at</summary>
            <ol>{inv.trace.map((s, i) => <li key={i}><code>{s.tool}({JSON.stringify(s.args)})</code> <span className="muted">{s.result.slice(0, 160)}</span></li>)}</ol>
          </details>
        </>
      )}
      {c.status === "suggested" && (
        <Can perm="cash.operate">
          <Act label="Confirm and post" kind="primary" run={() => I2C.confirmCase(tenant, c.caseId, w.name)} after={() => { after(); onClose(); }} />
        </Can>
      )}
    </Drawer>
  );
}

function Unapplied({ tenant, data, after }) {
  const [form, setForm] = useState({});
  const set = (ref, k, v) => setForm({ ...form, [ref]: { ...(form[ref] || {}), [k]: v } });
  return (
    <>
      {data.balances.length === 0 ? <Empty>No cash held on account.</Empty> : (
        <table>
          <thead><tr><th>Payment</th><th>Customer</th><th className="n">Held</th><th>Since</th><th>Re-apply to invoice</th><th>Or refund</th></tr></thead>
          <tbody>{data.balances.map((b) => {
            const f = form[b.paymentRef] || {};
            return (
              <tr key={b.paymentRef}>
                <td>{b.paymentRef} · <Original kind="receipts" id={b.paymentRef} /></td><td>{b.customerId || "-"}</td><td className="n">{money(b.openCents, b.currency)}</td><td>{b.since}</td>
                <td><Can perm="unapplied.manage"><input placeholder="Invoice" value={f.inv || ""} onChange={(e) => set(b.paymentRef, "inv", e.target.value)} />
                  <Act label="Re-apply" run={() => Target.reapply(tenant, b.paymentRef, f.inv || "", b.openCents)} after={after} /></Can></td>
                <td><Can perm="unapplied.manage"><input placeholder="Reason" value={f.why || ""} onChange={(e) => set(b.paymentRef, "why", e.target.value)} />
                  <Act label="Ask for refund" run={() => Target.askRefund(tenant, b.paymentRef, b.openCents, f.why || "")} after={after} /></Can></td>
              </tr>);
          })}</tbody>
        </table>
      )}
      {data.refunds.length > 0 && (
        <>
          <h3>Refunds</h3>
          <table>
            <thead><tr><th>Payment</th><th className="n">Amount</th><th>Reason</th><th>Asked by</th><th>Status</th><th></th></tr></thead>
            <tbody>{data.refunds.map((r) => (
              <tr key={r.id}><td>{r.paymentRef}</td><td className="n">{money(r.amountCents, r.currency)}</td><td>{r.reason}</td><td>{r.requestedBy}</td>
                <td><Status value={r.status} />{r.decidedBy && <span className="muted"> {r.decidedBy}</span>}</td>
                <td>{r.status === "pending" && <Can perm="refund.approve">
                  <Act label="Approve" kind="primary" run={() => Target.decideRefund(tenant, r.id, "approve")} after={after} />
                  <Act label="Reject" run={() => Target.decideRefund(tenant, r.id, "reject")} after={after} /></Can>}</td></tr>))}</tbody>
          </table>
          <p className="muted">A refund needs a second person: whoever asked cannot approve it.</p>
        </>
      )}
    </>
  );
}

function Remittances({ tenant, data, after }) {
  const [fix, setFix] = useState({});
  return (
    <>
      <Can perm="cash.operate">
        <label className="row">Upload a remittance (PDF or .eml)
          <input type="file" accept=".pdf,.eml,.txt" onChange={async (e) => {
            const f = e.target.files[0]; if (!f) return;
            const { content, base64 } = await readFile(f);
            try { await Target.uploadRemittance(tenant, f.name, content, base64); } catch (err) { alert(err.message); }
            e.target.value = ""; after();
          }} />
        </label>
      </Can>
      {data.remittances.length === 0 ? <Empty>No remittance advice read yet.</Empty> : (
        <table>
          <thead><tr><th>File</th><th>Payer</th><th>Payment ref</th><th className="n">Total</th><th>Read by</th><th>Status</th></tr></thead>
          <tbody>{data.remittances.map((r) => (
            <tr key={r.id}><td>{r.file}</td><td>{r.payer || "-"}</td><td>{r.paymentRef || "-"}</td><td className="n">{r.totalCents != null ? money(r.totalCents, r.currency || "INR") : "-"}</td>
              <td>{r.method}</td><td><Status value={r.status} /></td></tr>))}</tbody>
        </table>
      )}
      {data.tasks.filter((x) => x.status === "open").length > 0 && (
        <>
          <h3>Fields to check</h3>
          <table>
            <thead><tr><th>Field</th><th>Read as</th><th>Why</th><th>Correct value</th></tr></thead>
            <tbody>{data.tasks.filter((x) => x.status === "open").map((t) => (
              <tr key={t.id}><td>{t.field}</td><td><code>{t.value}</code></td><td>{t.reason}</td>
                <td><Can perm="cash.operate"><input value={fix[t.id] || ""} onChange={(e) => setFix({ ...fix, [t.id]: e.target.value })} placeholder="leave empty to accept" />
                  <Act label="Resolve" run={() => Target.fixField(tenant, String(t.id), fix[t.id] || undefined)} after={after} /></Can></td></tr>))}</tbody>
          </table>
        </>
      )}
    </>
  );
}
