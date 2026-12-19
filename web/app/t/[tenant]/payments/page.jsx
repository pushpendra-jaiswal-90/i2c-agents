"use client";

import Original from "@/components/original";

import { useEffect, useState } from "react";
import { useParams } from "next/navigation";
import { useWorkspace } from "@/components/workspace";
import { I2C, Target } from "@/lib/api";
import { Badge, Drawer, ErrorNote, Kpi, Loading, Money, useAction, useLoad } from "@/components/ui";

const kindLabel = {
  upi_psp: "UPI provider webhook",
  bank_api: "Bank API webhook",
  swift: "SWIFT (pacs.008 / camt.054 / MT103)",
  h2h_sftp: "Host-to-host SFTP drop",
  upload: "Console upload",
};

export default function DetectedPayments() {
  const { tenant } = useParams();
  const data = useLoad(() => I2C.intake(tenant), [tenant]);
  const [open, setOpen] = useState(null);
  // new payments arrive on their own: refresh every 5 seconds
  useEffect(() => {
    const id = setInterval(() => data.reload(), 5000);
    return () => clearInterval(id);
  }, [data.reload]);
  const d = data.data;

  return (
    <div className="page">
      <div className="page-head">
        <div>
          <h1>Detected payments</h1>
          <p className="muted">
            Payments picked up by themselves: UPI provider and bank webhooks, SWIFT messages, files landing in the bank inbox and uploads.
            Each payment is counted once however many sources report it, and matched as soon as it arrives.
          </p>
        </div>
      </div>
      <ErrorNote error={data.error} />
      {!d ? <Loading /> : (
        <>
          <AutoModePanel tenant={tenant} settings={d.settings} onSaved={data.reload} />
          <div className="kpis">
            <Kpi label="Detected">{d.payments.length}</Kpi>
            {d.caseStatus.map((s) => (
              <Kpi key={s.status} label={I2C.statusLabel(s.status)}>{s.n}</Kpi>
            ))}
          </div>

          <h2>Payments</h2>
          {d.payments.length === 0 ? (
            <p className="muted">No payments detected yet. Send a test event with the command line (see below) or upload a bank file.</p>
          ) : (
            <table>
              <thead>
                <tr><th>Detected</th><th>Payment</th><th>File</th><th>Payer</th><th className="n">Amount</th><th>Rail</th><th>Seen in</th><th>Match</th><th>Status</th></tr>
              </thead>
              <tbody>
                {d.payments.map((p) => (
                  <tr key={p.paymentRef} className="clickable" onClick={() => setOpen(p)}>
                    <td className="muted">{p.detectedAt}</td>
                    <td className="mono">{p.paymentRef}</td><td><Original kind="receipts" id={p.paymentRef} /></td>
                    <td>{p.customerId || p.payer || <span className="muted">unknown</span>}</td>
                    <td className="n"><Money cents={p.amountCents} currency={p.currency} /></td>
                    <td>{p.rail || "-"}</td>
                    <td>
                      {p.sources.join(", ")}
                      {p.confirmedByStatement ? <span className="badge good" title="Also on the bank statement">statement</span> : null}
                    </td>
                    <td>
                      {p.exceptionType ? I2C.exceptionLabel(p.exceptionType) : <span className="muted">-</span>}
                      {p.confidence !== null && p.confidence !== undefined ? <span className="muted"> · {p.confidence.toFixed(2)}</span> : null}
                    </td>
                    <td><Badge status={p.caseStatus || "unmatched_case"} /></td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}

          <h2>Received messages</h2>
          {d.messages.length === 0 ? <p className="muted">Nothing received since detection started.</p> : (
            <table className="compact">
              <thead>
                <tr><th>#</th><th>Received</th><th>Channel</th><th>Read as</th><th className="n">Payments</th><th>Status</th><th>File / reason</th></tr>
              </thead>
              <tbody>
                {d.messages.map((m) => (
                  <tr key={m.id}>
                    <td className="muted">{m.id}</td>
                    <td className="muted">{m.receivedAt}</td>
                    <td>{m.channel}</td>
                    <td>{m.format ? `${m.format}${m.profile ? ` (${m.profile})` : ""}` : "-"}</td>
                    <td className="n">{m.payments}</td>
                    <td><Badge status={m.status} /></td>
                    <td className={m.error ? "" : "mono muted"}>{m.error || m.fileName}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}

          <Channels tenant={tenant} channels={d.channels} />
          <AuditTrail tenant={tenant} />
        </>
      )}
      {open ? <PaymentDrawer tenant={tenant} p={open} onClose={() => setOpen(null)} onChanged={data.reload} /> : null}
    </div>
  );
}

function AutoModePanel({ tenant, settings, onSaved }) {
  const { name, can } = useWorkspace();
  const controls=useLoad(()=>Target.controls(tenant),[tenant]);
  const [threshold, setThreshold] = useState(settings.minConfidence.toFixed(2));
  const act = useAction();
  useEffect(() => setThreshold(settings.minConfidence.toFixed(2)), [settings.minConfidence]);
  const save = (change) => act.run("save", () => I2C.setAutoMode(tenant, { ...change, by: name }), onSaved);
  if(controls.error) return <ErrorNote error={controls.error}/>;
  if(!controls.data) return <Loading/>;
  const policy=controls.data.policy;
  if(policy.autonomy.cash_application==="shadow") return <div className="panel">
    <strong>Shadow mode · Posting blocked</strong>
    <p>Review proposed matches under Workspace → Controls. Cash application leaves invoice balances unchanged.</p>
  </div>;
  const errors = I2C.checkAutoMode({ minConfidence: threshold, by: name || "x".repeat(2) });
  return (
    <div className={`panel automode ${settings.autoPost ? "on" : "off"}`}>
      <div className="automode-row">
        <div>
          <strong>Intake auto mode is {settings.autoPost ? "on" : "off"}.</strong>{" "}
          {settings.autoPost
            ? `Matches need at least ${settings.minConfidence.toFixed(2)} confidence, current evaluation evidence and policy approval to post automatically.`
            : "Every payment is still detected and matched, then waits for a person to confirm."}{" "}
          Payments above the approval limit always need a named approver.
          {settings.updatedBy ? <span className="muted"> Last changed by {settings.updatedBy}, {settings.updatedAt}.</span> : null}
        </div>
      </div>
      <form className="automode-row" onSubmit={(e) => { e.preventDefault(); save({ minConfidence: threshold }); }}>
        <label>
          Your name <strong>{name}</strong>
        </label>
        <button type="button" className={settings.autoPost ? "secondary" : ""} disabled={!can("manager") || !!act.busy}
          onClick={() => save({ autoPost: !settings.autoPost })}>
          {settings.autoPost ? "Turn auto mode off" : "Turn auto mode on"}
        </button>
        <label>
          Confidence threshold{" "}
          <input type="number" min="0.5" max="1" step="0.01" value={threshold} onChange={(e) => setThreshold(e.target.value)} style={{ width: 80 }} />
        </label>
        <button type="submit" className="secondary" disabled={!can("manager") || !!act.busy || errors.length > 0 || Number(threshold) === settings.minConfidence}>
          Save threshold
        </button>
        <label className="check">
          <input type="checkbox" checked={settings.watchInbox} disabled={!can("manager") || !!act.busy}
            onChange={(e) => save({ watchInbox: e.target.checked })} /> Watch the bank inbox
        </label>
      </form>
      {errors.length > 0 && name ? <div className="note warn">{errors.join(" ")}</div> : null}
      <ErrorNote error={act.error} />
    </div>
  );
}

function Channels({ tenant, channels }) {
  const { name, can } = useWorkspace();
  const [secret, setSecret] = useState(null);
  const act = useAction();
  const origin = typeof window === "undefined" ? "" : window.location.origin;
  const rotate = (c) => {
    act.run(`rotate-${c}`, () => I2C.rotateSecret(tenant, c, name), (r) => setSecret(r));
  };
  return (
    <>
      <h2>Channels</h2>
      <p className="muted small">
        Each sender signs its requests with the channel’s secret; unsigned, wrongly signed or replayed requests are refused and logged.
        Only an individual owner or enterprise manager can rotate a secret. The new secret is shown once.
      </p>
      <ErrorNote error={act.error} />
      {secret ? (
        <div className="note good">
          New secret for <strong>{secret.channelId}</strong> (shown once): <code>{secret.secret}</code>
          <div className="small">{secret.howToSign}</div>
        </div>
      ) : null}
      <table className="compact">
        <thead><tr><th>Channel</th><th>Kind</th><th>Read with</th><th>Signature</th><th>Endpoint</th><th /></tr></thead>
        <tbody>
          {channels.map((c) => (
            <tr key={c.channelId}>
              <td className="mono">{c.channelId}</td>
              <td>{kindLabel[c.kind] || c.kind}</td>
              <td>{c.profile || "detected from content"}</td>
              <td>{c.webhookPath ? c.signature : "-"}</td>
              <td className="mono small">{c.webhookPath ? `POST ${origin}${c.webhookPath}` : c.kind === "h2h_sftp" ? "data/inbox/" + tenant + "/" : "Bank files page"}</td>
              <td>
                {c.webhookPath ? (
                  <button className="link" disabled={!can("manager") || !!act.busy} onClick={() => rotate(c.channelId)}>Rotate secret</button>
                ) : null}
              </td>
            </tr>
          ))}
        </tbody>
      </table>
      <p className="muted small">
        Try it: <code>docker compose run --rm agent intake simulate --tenant {tenant} --channel {channels.find((c) => c.webhookPath)?.channelId || "swift"}</code> sends
        a signed test payment for the oldest open invoice.
      </p>
    </>
  );
}

function AuditTrail({ tenant, subject }) {
  const rows = useLoad(() => I2C.audit(tenant, subject ? { subject, limit: 100 } : { limit: 60 }), [tenant, subject]);
  return (
    <>
      <h2>{subject ? "Audit trail" : "Audit trail (latest)"}</h2>
      <ErrorNote error={rows.error} />
      {!rows.data ? <Loading /> : rows.data.length === 0 ? <p className="muted">Nothing recorded yet.</p> : (
        <table className="compact audit">
          <thead><tr><th>When (UTC)</th><th>Who</th><th>What</th><th>Subject</th><th>Details</th></tr></thead>
          <tbody>
            {rows.data.map((a) => (
              <tr key={a.id}>
                <td className="muted">{a.at}</td>
                <td>{a.actor}</td>
                <td>{I2C.auditActionLabel(a.action)}</td>
                <td className="mono small">{a.subject || ""}</td>
                <td className="mono small wrap">
                  {a.before ? <>before {a.before} → after {a.after}<br /></> : null}
                  {a.details !== "{}" ? a.details : ""}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </>
  );
}

function PaymentDrawer({ tenant, p, onClose, onChanged }) {
  const { name, can } = useWorkspace();
  const act = useAction();
  return (
    <Drawer title={p.paymentRef} onClose={onClose}>
      <ErrorNote error={act.error} />
      <div className="facts">
        <div><span>Amount</span><Money cents={p.amountCents} currency={p.currency} /></div>
        <div><span>Customer</span>{p.customerId || p.payer || "unknown"}</div>
        <div><span>Rail</span>{p.rail || "-"}</div>
        <div><span>First seen</span>{p.firstChannel} · {p.firstFormat || "-"}</div>
        <div><span>Sources</span>{p.sources.join(", ")}</div>
        <div><span>Status</span><Badge status={p.caseStatus || "unmatched_case"} /></div>
      </div>
      {p.caseStatus === "suggested" ? (
        <form className="approve" onSubmit={(e) => {
          e.preventDefault();
          act.run("confirm", () => I2C.confirmCase(tenant, p.caseId, name), async () => { await onChanged(); onClose(); });
        }}>
          <p>Auto mode was off when this payment arrived. Check the match on the Receipts page, then confirm it to post.</p>
          <strong>{name}</strong>
          <button disabled={!can("operator") || !!act.busy}>{act.busy ? "Posting…" : "Confirm and post"}</button>
        </form>
      ) : null}
      {p.caseId ? <p><a href={`/t/${tenant}/receipts?case=${encodeURIComponent(p.caseId)}`}>Open the receipt</a></p> : null}
      <AuditTrail tenant={tenant} subject={p.paymentRef} />
    </Drawer>
  );
}
