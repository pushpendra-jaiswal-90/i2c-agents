"use client";
import Original from "@/components/original";

import { Suspense, useEffect, useState } from "react";
import { useParams, useSearchParams } from "next/navigation";
import { I2C } from "@/lib/api";
import { ActionLog, Badge, Drawer, ErrorNote, Kpi, Loading, Money, useAction, useLoad } from "@/components/ui";
import { useWorkspace } from "@/components/workspace";
import { PayModes } from "@/components/paymodes";

const modeLabel = {
  UPI: "UPI", VA: "Virtual account", BANK_TRANSFER: "Bank transfer", SEPA: "SEPA", SWIFT: "SWIFT wire",
  SRVA: "Rupee vostro", CIPS: "CIPS", CARD: "Card / wallet (processor)", LOCAL_COLLECTION: "Local transfer (processor)",
};

export default function PaymentRequestsPage() {
  return <Suspense fallback={<Loading />}><PaymentRequests /></Suspense>;
}

function PaymentRequests() {
  const { tenant } = useParams();
  const data = useLoad(() => I2C.requests(tenant), [tenant]);
  const [open, setOpen] = useState(null);
  const search = useSearchParams();
  // payments and payouts arrive by themselves: refresh every 5 seconds
  useEffect(() => {
    const id = setInterval(() => data.reload(), 5000);
    return () => clearInterval(id);
  }, [data.reload]);
  const d = data.data;
  return (
    <div className="page">
      <div className="page-head">
        <div>
          <h1>Payment requests</h1>
          <p className="muted">
            Ask a customer to pay an invoice in every way that is open to them, legally, from their country: UPI, a virtual account, bank
            transfer, SEPA, SWIFT, rupee vostro, or card and local transfer through your processors. Each request shows whether the
            invoice is paid, and whether the money has reached your bank.
          </p>
        </div>
      </div>
      <ErrorNote error={data.error} />
      {!d ? <Loading /> : (
        <>
          <div className="kpis">
            <Kpi label="Requests">{d.requests.length}</Kpi>
            {d.statuses.map((s) => <Kpi key={s.status} label={I2C.statusLabel(s.status)}>{s.n}</Kpi>)}
            <Kpi label="Payouts waiting for the bank">{d.settlements.filter((s) => s.status === "processed").length}</Kpi>
          </div>
          <NewRequest tenant={tenant} initialInvoice={search.get("invoice") || ""} onCreated={(id) => { data.reload(); setOpen(id); }} />

          <h2>Requests</h2>
          {d.requests.length === 0 ? <p className="muted">No requests yet.</p> : (
            <table>
              <thead>
                <tr><th>Request</th><th>Invoice</th><th>Customer</th><th className="n">Amount</th><th className="n">Paid</th><th>Payment</th><th>Settlement</th><th>Ways to pay</th><th>Expires</th></tr>
              </thead>
              <tbody>
                {d.requests.map((r) => (
                  <tr key={r.requestId} className="clickable" onClick={() => setOpen(r.requestId)}>
                    <td className="mono">{r.requestId}</td>
                    <td className="mono">{r.invoiceId} · <Original kind="invoices" id={r.invoiceId} /></td>
                    <td>{r.customerName}</td>
                    <td className="n"><Money cents={r.amountCents} currency={r.currency} /></td>
                    <td className="n"><Money cents={r.paidCents} currency={r.currency} /></td>
                    <td><Badge status={r.status} /></td>
                    <td><Badge status={r.settlementStatus} /></td>
                    <td className="small">{r.modes.map((m) => modeLabel[m.split(":")[0]] + (m.includes(":") ? ` (${m.split(":")[1]})` : "")).join(", ")}</td>
                    <td className="muted">{r.expiresAt}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}

          <SettleInvoice tenant={tenant} onDone={data.reload} />

          <h2>Processor payouts</h2>
          <p className="muted small">
            A processor pays out to your bank after its fees. A payout is <em>paid out by processor</em> when it says so, and <em>in our bank</em> once
            the bank statement or bank API shows the credit with the same UTR. Payouts are never treated as customer payments.
          </p>
          {d.settlements.length === 0 ? <p className="muted">No payouts yet.</p> : (
            <table className="compact">
              <thead><tr><th>When</th><th>Processor</th><th>Payout</th><th className="n">Net</th><th className="n">Fees + tax</th><th className="n">Payments</th><th>UTR</th><th>Status</th></tr></thead>
              <tbody>
                {d.settlements.map((s) => (
                  <tr key={s.processor + s.settlementId}>
                    <td className="muted">{s.at}</td><td>{s.processor}</td><td className="mono">{s.settlementId}</td>
                    <td className="n"><Money cents={s.netCents} currency={s.currency} /></td>
                    <td className="n"><Money cents={s.feeCents + s.taxCents} currency={s.currency} /></td>
                    <td className="n">{s.unallocated ? <span className="badge warn">unallocated</span> : s.payments}</td>
                    <td className="mono small">{s.utr || "-"}</td>
                    <td><Badge status={s.status} /></td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}

          <h2>Processors</h2>
          <table className="compact">
            <thead><tr><th>Processor</th><th>Connected</th><th>Webhook</th><th>Serves merchants in</th><th>Settles</th></tr></thead>
            <tbody>
              {d.processors.map((p) => (
                <tr key={p.id}>
                  <td>{p.name}</td>
                  <td>{p.connected ? <span className="badge good">connected</span> : <span className="muted">no</span>}</td>
                  <td className="mono small">{p.webhookPath ? `POST ${p.webhookPath}` : "-"}</td>
                  <td className="small">{p.merchantCountries.join(" ")}</td>
                  <td className="small">{p.settlement}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </>
      )}
      {open ? <RequestDrawer tenant={tenant} id={open} processors={d ? d.processors.filter((p) => p.connected) : []} onClose={() => setOpen(null)} onChanged={data.reload} /> : null}
    </div>
  );
}

function NewRequest({ tenant, initialInvoice, onCreated }) {
  const { name, can } = useWorkspace();
  const invoices = useLoad(() => I2C.invoices(tenant, { status: "open", limit: 200 }), [tenant]);
  const [form, setForm] = useState({ invoiceId: initialInvoice, modes: [], expiresInDays: "15", purpose: "", licenseRef: "" });
  const [created, setCreated] = useState(null);
  const act = useAction();
  const set = (k) => (e) => setForm({ ...form, [k]: e.target.value });
  const toggle = (m) => setForm({ ...form, modes: form.modes.includes(m) ? form.modes.filter((x) => x !== m) : [...form.modes, m] });
  const full = { ...form, by: name };
  const errors = I2C.checkRequest(full);
  const submit = (e) => {
    e.preventDefault();
    act.run("create", () => I2C.createRequest(tenant, full), (r) => { setCreated(r); onCreated(r.requestId); });
  };
  return (
    <form className="panel" onSubmit={submit}>
      <h2>Request a payment</h2>
      <div className="form-grid">
        <label>Invoice
          <select value={form.invoiceId} onChange={set("invoiceId")} required>
            <option value="">Pick an open invoice</option>
            {(invoices.data || []).map((i) => (
              <option key={i.invoiceId} value={i.invoiceId}>{i.invoiceId} · {i.customerName} · {I2C.formatMoney(i.openCents, i.currency)} open</option>
            ))}
          </select>
        </label>
        <label>Sent by <strong>{name}</strong></label>
        <label>Open for (days) <input type="number" min="1" max="90" value={form.expiresInDays} onChange={set("expiresInDays")} /></label>
        <label>Purpose (cross-border) <input value={form.purpose} onChange={set("purpose")} placeholder="goods, services, medicine ..." /></label>
        <label>License reference <input value={form.licenseRef} onChange={set("licenseRef")} placeholder="only if you hold one" /></label>
      </div>
      <div className="chips">
        <span className="muted small">Ways to offer (none ticked = every one that is open):</span>
        {I2C.payModes().map((m) => (
          <label key={m} className="check"><input type="checkbox" checked={form.modes.includes(m)} onChange={() => toggle(m)} /> {modeLabel[m]}</label>
        ))}
      </div>
      <button type="submit" disabled={!can("operator") || !!act.busy || errors.length > 0}>{act.busy ? "Checking routes…" : "Create request"}</button>
      {form.invoiceId && errors.length > 0 ? <div className="note warn">{errors.join(" ")}</div> : null}
      <ErrorNote error={act.error} />
      {created ? (
        <div className={`note ${created.status === "open" ? "good" : "warn"}`}>
          {created.requestId}: {I2C.statusLabel(created.status)}. {created.summary}{" "}
          {created.status === "open" ? <>Send the customer <a href={created.payPath} target="_blank" rel="noreferrer">this pay page</a>.</> :
            "Compliance must clear it before the customer sees any way to pay."}
        </div>
      ) : null}
    </form>
  );
}

function RequestDrawer({ tenant, id, processors, onClose, onChanged }) {
  const data = useLoad(() => I2C.request(tenant, id), [tenant, id]);
  const { name, can, demo } = useWorkspace();
  const [note, setNote] = useState("");
  const act = useAction();
  const d = data.data;
  const after = () => { data.reload(); onChanged(); };
  const origin = typeof window === "undefined" ? "" : window.location.origin;
  return (
    <Drawer title={`Payment request ${id}`} onClose={onClose}>
      <ErrorNote error={data.error || act.error} />
      {!d ? <Loading /> : (
        <>
          <p>
            <strong>{d.row.customerName}</strong> · invoice <span className="mono">{d.row.invoiceId}</span> ·{" "}
            <Money cents={d.row.paidCents} currency={d.row.currency} /> of <Money cents={d.row.amountCents} currency={d.row.currency} /> paid
          </p>
          <p><Badge status={d.row.status} /> <Badge status={d.row.settlementStatus} /> <span className="muted small">expires {d.row.expiresAt} · created by {d.row.createdBy}, {d.row.createdAt}</span></p>
          <div className={`note ${d.row.verdict === "available" ? "good" : "warn"}`}>{d.summary}</div>
          <p className="small">Customer's pay page: <a href={d.row.payPath} target="_blank" rel="noreferrer" className="mono">{origin}{d.row.payPath}</a> · reference <span className="mono">{d.reference}</span></p>

          {d.row.status === "compliance_review" ? (
            <div className="panel">
              <strong>Compliance review.</strong> The customer sees no way to pay until someone in compliance records what was checked.
              {d.route ? <ul className="small">{d.route.regimes.filter((g) => g.status !== "clear").map((g) => <li key={g.regime}><strong>{g.name}:</strong> {g.finding}</li>)}</ul> : null}
              <input value={note} onChange={(e) => setNote(e.target.value)} placeholder="What was checked: screening result, license, purpose" style={{ width: "100%" }} />
              <button disabled={!can("approver") || !!act.busy || note.trim().length < 5} onClick={() => act.run("clear", () => I2C.clearRequest(tenant, id, name, note), after)}>
                Clear as {name || "…"}
              </button>
            </div>
          ) : null}

          <h3>Ways to pay</h3>
          <PayModes modes={d.modes} />
          {d.withheld.length > 0 ? (
            <details><summary className="small">Not offered ({d.withheld.length})</summary>
              <ul className="small">{d.withheld.map((w, i) => <li key={i}><strong>{w.label}:</strong> {w.value}</li>)}</ul>
            </details>
          ) : null}

          <h3>Payments through processors</h3>
          {d.payments.length === 0 ? <p className="muted small">None. Direct payments (UPI, virtual account, transfers) show up in Receipts and update this request by themselves.</p> : (
            <table className="compact">
              <thead><tr><th>At</th><th>Processor</th><th>Payment</th><th className="n">Amount</th><th className="n">Fees</th><th>Status</th><th>Posting</th><th>Payout</th></tr></thead>
              <tbody>
                {d.payments.map((p) => (
                  <tr key={p.processor + p.paymentId}>
                    <td className="muted">{p.at}</td><td>{p.processor}</td><td className="mono small">{p.paymentId}</td>
                    <td className="n"><Money cents={p.amountCents} currency={p.currency} /></td>
                    <td className="n"><Money cents={p.feeCents + p.taxCents} currency={p.currency} /></td>
                    <td><Badge status={p.status} />{p.error ? <div className="small muted">{p.error}</div> : null}</td>
                    <td><Badge status={p.postingStatus} /></td>
                    <td className="mono small">{p.settlementId || (p.status === "captured" ? "pending" : "-")}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}

          {demo && processors.length > 0 && !["cancelled", "compliance_review"].includes(d.row.status) ? (
            <div className="panel">
              <strong>Demo: be the processor.</strong> <span className="muted small">Sends a signed webhook in the processor's own format to this installation.</span>
              {processors.map((p) => (
                <div key={p.id} className="chips">
                  <span className="mono">{p.id}</span>
                  {["captured", "failed", "refunded", "settled", "bank_credit"].map((k) => (
                    <button key={k} className="secondary small" disabled={!!act.busy} onClick={() => act.run(`${p.id}-${k}`, () => I2C.simulateProcessor(tenant, id, p.id, k), after)}>
                      {k === "bank_credit" ? "payout reaches bank" : k}
                    </button>
                  ))}
                </div>
              ))}
            </div>
          ) : null}
          <ActionLog result={act.result} onClose={act.clear} />

          <h3>Timeline</h3>
          <table className="compact">
            <tbody>
              {d.timeline.map((a) => (
                <tr key={a.id}><td className="muted">{a.at}</td><td>{a.actor}</td><td>{a.action}</td><td className="mono small">{a.details.slice(0, 180)}</td></tr>
              ))}
            </tbody>
          </table>
          {!["paid", "cancelled", "refunded"].includes(d.row.status) ? (
            <button className="link" disabled={!can("operator") || !!act.busy} onClick={() => act.run("cancel", () => I2C.cancelRequest(tenant, id, name), after)}>Cancel this request</button>
          ) : null}
        </>
      )}
    </Drawer>
  );
}

function SettleInvoice({ tenant, onDone }) {
  const { name, can } = useWorkspace();
  const [form, setForm] = useState({ invoiceId: "", amount: "", method: "cheque", reference: "" });
  const act = useAction();
  const set = (k) => (e) => setForm({ ...form, [k]: e.target.value });
  return (
    <form className="panel" onSubmit={(e) => { e.preventDefault(); act.run("settle", () => I2C.settleInvoice(tenant, { ...form, by: name }), onDone); }}>
      <h2>Settle an invoice by hand</h2>
      <p className="muted small">For money that came in another way: a cheque, cash, a demand draft, netting against a payable. It posts through the same approval limits.</p>
      <div className="form-grid">
        <label>Invoice <input value={form.invoiceId} onChange={set("invoiceId")} placeholder="INV-..." required /></label>
        <label>Amount <input value={form.amount} onChange={set("amount")} placeholder="59,000.00" required /></label>
        <label>Method
          <select value={form.method} onChange={set("method")}>{I2C.settleMethods().map((m) => <option key={m} value={m}>{m.replace("_", " ")}</option>)}</select>
        </label>
        <label>Reference <input value={form.reference} onChange={set("reference")} placeholder="cheque no., receipt no., UTR" required /></label>
        <label>Recorded by <strong>{name}</strong></label>
      </div>
      <button type="submit" disabled={!can("treasury") || !!act.busy}>Settle</button>
      <ErrorNote error={act.error} />
      <ActionLog result={act.result} onClose={act.clear} />
    </form>
  );
}
