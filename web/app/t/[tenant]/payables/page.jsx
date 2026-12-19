"use client";

import Original from "@/components/original";

import { useState } from "react";
import { useParams } from "next/navigation";
import { useWorkspace } from "@/components/workspace";
import { I2C } from "@/lib/api";
import { ActionLog, Badge, DocFrame, DownloadHtml, Drawer, ErrorNote, Loading, Money, useAction, useLoad } from "@/components/ui";

const today = () => new Date().toISOString().slice(0, 10);

export default function Payables() {
  const { tenant } = useParams();
  const { role, demo, can, name: approver } = useWorkspace();
  const bills = useLoad(() => I2C.bills(tenant), [tenant]);
  const runs = useLoad(() => I2C.runs(tenant), [tenant]);
  const act = useAction();
  const [asOf, setAsOf] = useState("2026-12-18");
  const [execDate, setExecDate] = useState("2026-12-18");
  const [advice, setAdvice] = useState(null);
  const reload = () => Promise.all([bills.reload(), runs.reload()]);
  const approvedDrafts = (runs.data || []).filter((r) => r.status === "draft" && r.approvedBy).length;
  const sent = (runs.data || []).filter((r) => r.status === "file_built").length;

  return (
    <div className="page">
      <div className="page-head">
        <div>
          <h1>Payables</h1>
          <p className="muted">
            {role === "individual"
              ? "Review and approve your own draft, then release it to create the bank file. No second person is needed."
              : "An operator proposes the run, an approver signs off, and treasury releases the bank file."}
          </p>
        </div>
      </div>
      <ErrorNote error={act.error || bills.error || runs.error} />
      <ActionLog result={act.result} onClose={act.clear} />

      <div className="steps">
        <form className="step" onSubmit={(e) => { e.preventDefault(); act.run("propose", () => I2C.proposeRun(tenant, asOf, execDate), reload); }}>
          <div className="step-n">1</div>
          <div>
            <strong>Propose a payment run</strong>
            <p className="muted small">Bills due by the date, net of TDS, one run per currency. Unverified vendors and bills on hold are left out.</p>
            <div className="row">
              <label>Due by <input type="date" value={asOf} onChange={(e) => setAsOf(e.target.value)} required /></label>
              <label>Pay on <input type="date" value={execDate} min={today() > execDate ? undefined : today()} onChange={(e) => setExecDate(e.target.value)} required /></label>
              <button disabled={!can("operator") || !!act.busy}>{act.busy === "propose" ? "Proposing…" : "Propose"}</button>
            </div>
          </div>
        </form>
        <div className="step">
          <div className="step-n">2</div>
          <div>
            <strong>Approve each run</strong>
            <p className="muted small">Every run needs a named approver, whatever the amount. Use the Approve button on a draft run below.</p>
            {can("approver") && <span>Approve as <strong>{approver}</strong></span>}
          </div>
        </div>
        <div className="step">
          <div className="step-n">3</div>
          <div>
            <strong>Release</strong>
            <p className="muted small">{approvedDrafts} approved run(s) ready. Builds the payment file for the bank and the advices for vendors.</p>
            <button disabled={!can("treasury") || !!act.busy || approvedDrafts === 0} onClick={() => act.run("release", () => I2C.releaseRuns(tenant, execDate), reload)}>
              {act.busy === "release" ? "Releasing…" : "Release approved runs"}
            </button>
          </div>
        </div>
        {demo && can("treasury") && <div className="step">
          <div className="step-n">4</div>
          <div>
            <strong>Bank status</strong>
            <p className="muted small">Demo: a simulated bank answers each file with a pain.002 (one vendor’s account is closed).</p>
            <button className="secondary" disabled={!!act.busy || sent === 0} onClick={() => act.run("bank", () => I2C.simulateBank(tenant), reload)}>
              {act.busy === "bank" ? "Waiting for the bank…" : "Simulate bank response"}
            </button>
          </div>
        </div>}
      </div>

      <h2>Payment runs</h2>
      {runs.loading && !runs.data ? <Loading /> : null}
      {runs.data && runs.data.length === 0 ? <p className="muted">No runs yet.</p> : null}
      {(runs.data || []).map((r) => (
        <section key={r.runId} className="run">
          <div className="run-head">
            <div>
              <span className="mono">{r.runId}</span> <Badge status={r.status} />
              <div className="muted small">
                {r.payments.length} payment(s) · created {r.createdAt}
                {r.approvedBy ? ` · approved by ${r.approvedBy}` : ""}
                {r.fileName ? ` · ${r.fileName}` : ""}
              </div>
            </div>
            <div className="run-total"><Money cents={r.totalCents} currency={r.currency} /></div>
            {r.status === "draft" && !r.approvedBy ? (
              <button disabled={!can("approver") || !!act.busy} title={`Approve as ${approver}`}
                onClick={() => act.run("approve", () => I2C.approveRun(tenant, r.runId, approver), reload)}>
                Approve
              </button>
            ) : null}
          </div>
          <table className="compact">
            <thead>
              <tr><th>Payment</th><th>File</th><th>Vendor</th><th>Rail</th><th className="n">Amount</th><th className="n">TDS</th><th>Status</th><th>Bank ref</th><th></th></tr>
            </thead>
            <tbody>
              {r.payments.map((p) => (
                <tr key={p.paymentId}>
                  <td className="mono">{p.paymentId}</td><td><Original kind="payments" id={p.paymentId} /></td>
                  <td>{p.vendorName}</td>
                  <td>{p.rail}</td>
                  <td className="n"><Money cents={p.amountCents} currency={p.currency} /></td>
                  <td className="n">{p.tdsCents ? <Money cents={p.tdsCents} currency={p.currency} /> : ""}</td>
                  <td><Badge status={p.status} />{p.reasonText ? <div className="muted small">{p.reasonText}</div> : null}</td>
                  <td className="mono small">{p.bankRef || ""}</td>
                  <td>{r.status !== "draft" ? <button className="link" onClick={() => setAdvice(p.paymentId)}>Advice</button> : null}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </section>
      ))}

      <h2>Bills</h2>
      {bills.data ? (
        <table>
          <thead>
            <tr><th>Bill</th><th>File</th><th>Vendor</th><th>Vendor’s number</th><th>Due</th><th className="n">Gross</th><th className="n">Open</th><th>Status</th></tr>
          </thead>
          <tbody>
            {bills.data.map((b) => (
              <tr key={b.billId}>
                <td className="mono">{b.billId}</td><td><Original kind="bills" id={b.billId} /></td>
                <td>{b.vendorName}{!b.bankVerified ? <div className="note-inline bad">bank details not verified</div> : null}</td>
                <td>{b.vendorBillNo}</td>
                <td>{b.dueDate}</td>
                <td className="n"><Money cents={b.grossCents} currency={b.currency} /></td>
                <td className="n"><Money cents={b.openCents} currency={b.currency} /></td>
                <td><Badge status={b.status} /></td>
              </tr>
            ))}
          </tbody>
        </table>
      ) : <Loading />}
      {advice ? <AdviceDrawer tenant={tenant} id={advice} onClose={() => setAdvice(null)} /> : null}
    </div>
  );
}

function AdviceDrawer({ tenant, id, onClose }) {
  const doc = useLoad(() => I2C.adviceHtml(tenant, id), [tenant, id]);
  return (
    <Drawer title={`Payment advice ${id}`} onClose={onClose}>
      <ErrorNote error={doc.error} />
      {doc.data ? (
        <>
          <div className="actions right"><DownloadHtml html={doc.data.html} name={`${id}.html`} /></div>
          <DocFrame html={doc.data.html} title={`Payment advice ${id}`} />
        </>
      ) : <Loading what="Rendering" />}
    </Drawer>
  );
}
