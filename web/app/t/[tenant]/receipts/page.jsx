"use client";

import Original from "@/components/original";

import { Suspense, useState } from "react";
import { useParams, useRouter, useSearchParams } from "next/navigation";
import { useWorkspace } from "@/components/workspace";
import { I2C } from "@/lib/api";
import { ActionLog, Badge, Drawer, ErrorNote, Loading, Money, useAction, useLoad } from "@/components/ui";

const filters = [
  ["", "All"],
  ["awaiting_approval", "Awaiting approval"],
  ["needs_review", "Needs review"],
  ["suggested", "Suggested"],
  ["posted", "Posted"],
];

export default function Page() {
  return (
    <Suspense fallback={<div className="page"><Loading /></div>}>
      <Receipts />
    </Suspense>
  );
}

function Receipts() {
  const { tenant } = useParams();
  const router = useRouter();
  const params = useSearchParams();
  const status = params.get("status") || "";
  const cases = useLoad(() => I2C.cases(tenant), [tenant]);
  const [open, setOpen] = useState(params.get("case")); // linked from Needs attention
  const { can } = useWorkspace();
  const act = useAction();
  const rows = (cases.data || []).filter((c) => !status || c.status === status);
  const approved = (cases.data || []).filter((c) => c.status === "awaiting_approval").length;

  return (
    <div className="page">
      <div className="page-head">
        <div>
          <h1>Receipts</h1>
          <p className="muted">Every incoming payment, from any bank file, with what the cash application agent did with it.</p>
        </div>
        <div className="actions">
          <button disabled={!can("operator") || !!act.busy} onClick={() => act.run("run", () => I2C.runCashApplication(tenant), cases.reload)}>
            {act.busy === "run" ? "Running…" : "Run cash application"}
          </button>
          <button className="secondary" disabled={!can("treasury") || !!act.busy || approved === 0} title="Posts the receipts a person has approved"
            onClick={() => act.run("resume", () => I2C.resumeApproved(tenant), cases.reload)}>
            {act.busy === "resume" ? "Posting…" : "Post approved receipts"}
          </button>
        </div>
      </div>
      <ErrorNote error={act.error || cases.error} />
      <ActionLog result={act.result} onClose={act.clear} />

      <div className="chips" role="tablist">
        {filters.map(([v, label]) => (
          <button key={v} role="tab" aria-selected={status === v} className={status === v ? "chip on" : "chip"}
            onClick={() => router.replace(v ? `?status=${v}` : "?", { scroll: false })}>
            {label}
            <span className="count">{(cases.data || []).filter((c) => !v || c.status === v).length}</span>
          </button>
        ))}
      </div>

      {cases.loading && !cases.data ? <Loading /> : null}
      {cases.data && rows.length === 0 ? (
        <p className="muted">{cases.data.length === 0 ? "No receipts yet. Run cash application to process the bank files in the inbox." : "Nothing here."}</p>
      ) : null}
      {rows.length > 0 ? (
        <table>
          <thead>
            <tr>
              <th>Bank reference</th><th>File</th>
              <th>Customer</th>
              <th>Rail</th>
              <th>Source</th>
              <th className="n">Amount</th>
              <th>Outcome</th>
              <th className="n">Confidence</th>
              <th>Status</th>
            </tr>
          </thead>
          <tbody>
            {rows.map((c) => (
              <tr key={c.caseId} className="clickable" onClick={() => setOpen(c.caseId)} tabIndex={0}
                onKeyDown={(e) => e.key === "Enter" && setOpen(c.caseId)}>
                <td className="mono">{c.paymentRef}</td><td><Original kind="receipts" id={c.paymentRef} /></td>
                <td>{c.customerId || <span className="muted">unknown</span>}</td>
                <td>{c.rail || ""}</td>
                <td className="muted">{c.sourceFormat || ""}</td>
                <td className="n">
                  <Money cents={c.amountCents} currency={c.currency} />
                </td>
                <td>{I2C.exceptionLabel(c.exceptionType)}</td>
                <td className="n">{c.confidence.toFixed(2)}</td>
                <td>
                  <Badge status={c.status} />
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      ) : null}
      {open ? <CaseDrawer tenant={tenant} caseId={open} onClose={() => setOpen(null)} onChanged={cases.reload} /> : null}
    </div>
  );
}

function CaseDrawer({ tenant, caseId, onClose, onChanged }) {
  const d = useLoad(() => I2C.caseDetail(tenant, caseId), [tenant, caseId]);
  const { role, name: approver } = useWorkspace();
  const act = useAction();
  const c = d.data;
  return (
    <Drawer title={c ? c.row.paymentRef : caseId} onClose={onClose}>
      <ErrorNote error={d.error || act.error} />
      {!c ? <Loading /> : (
        <>
          <div className="facts">
            <div><span>Amount</span><Money cents={c.row.amountCents} currency={c.row.currency} /></div>
            <div><span>Customer</span>{c.row.customerId || "unknown"}</div>
            <div><span>Rail</span>{c.row.rail || "-"}</div>
            <div><span>Bank file format</span>{c.row.sourceFormat || "-"}</div>
            <div><span>Outcome</span>{I2C.exceptionLabel(c.row.exceptionType)}</div>
            <div><span>Status</span><Badge status={c.row.status} /></div>
          </div>
          <h3>Explanation</h3>
          <p className="explain">{c.explanation}</p>
          {c.applications.length > 0 ? (
            <>
              <h3>Applied to</h3>
              <table className="compact">
                <thead>
                  <tr><th>Invoice</th><th>File</th><th className="n">Applied</th><th className="n">Deduction</th><th>Reason</th><th>Matched by</th></tr>
                </thead>
                <tbody>
                  {c.applications.map((a) => (
                    <tr key={a.invoiceId}>
                      <td className="mono">{a.invoiceId}</td><td><Original kind="invoices" id={a.invoiceId} /></td>
                      <td className="n"><Money cents={a.appliedCents} currency={c.row.currency} /></td>
                      <td className="n">{a.deductionCents ? <Money cents={a.deductionCents} currency={c.row.currency} /> : ""}</td>
                      <td>
                        {a.adjustments.length > 0 ? a.adjustments.map((j) => j.reasonCode).join(", ") : a.reasonCode || ""}
                        {a.bankChargesCents ? <> bank charges <Money cents={a.bankChargesCents} currency={c.row.currency} /></> : null}
                      </td>
                      <td className="muted">{a.matchMethod}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </>
          ) : null}
          {c.unappliedCents ? (
            <p>Unapplied: <Money cents={c.unappliedCents} currency={c.row.currency} /></p>
          ) : null}
          {c.notes.length > 0 ? (
            <>
              <h3>Notes</h3>
              <ul>{c.notes.map((n, i) => <li key={i}>{n}</li>)}</ul>
            </>
          ) : null}
          {c.approvals.length > 0 ? (
            <>
              <h3>Approvals</h3>
              <ul>
                {c.approvals.map((a, i) => (
                  <li key={i}>
                    {a.approver} approved <Money cents={a.amountCents} currency={a.currency} /> on {a.at}
                  </li>
                ))}
              </ul>
            </>
          ) : null}
          {c.row.status === "suggested" && ["individual","operator"].includes(role) ? (
            <form className="approve" onSubmit={(e) => {
              e.preventDefault();
              act.run("confirm", () => I2C.confirmCase(tenant, caseId, approver), () => Promise.all([d.reload(), onChanged()]));
            }}>
              <p>Auto mode was off when this payment arrived, so the match above waits for a person. Confirm it to post
                (amounts above the approval limit still go to a named approver).</p>
              <strong>{approver}</strong>
              <button disabled={!!act.busy}>{act.busy === "confirm" ? "Posting…" : "Confirm and post"}</button>
            </form>
          ) : null}
          {c.row.status === "awaiting_approval" && c.approvals.length === 0 && ["individual","approver"].includes(role) ? (
            <form className="approve" onSubmit={(e) => {
              e.preventDefault();
              act.run("approve", () => I2C.approveCase(tenant, caseId, approver), () => Promise.all([d.reload(), onChanged()]));
            }}>
              <h3>Approve this posting</h3>
              <p className="muted">
                The gateway holds postings over the limit for {c.row.currency}. Your approval covers exactly{" "}
                <Money cents={c.row.amountCents - c.unappliedCents} currency={c.row.currency} />. Then use “Post approved receipts”.
              </p>
              <label>
                Approver
                <strong>{approver}</strong>
              </label>
              <button disabled={!!act.busy}>{act.busy ? "Approving…" : "Approve"}</button>
            </form>
          ) : null}
          <ActionLog result={act.result} />
        </>
      )}
    </Drawer>
  );
}
