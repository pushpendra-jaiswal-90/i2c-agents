"use client";

import Original from "@/components/original";

import Link from "next/link";
import { useState } from "react";
import { useParams } from "next/navigation";
import { I2C } from "@/lib/api";
import { Badge, Band, ErrorNote, Kpi, Loading, Money, useLoad } from "@/components/ui";
import { DecisionCard, OrdersChart, OverrideForm } from "@/components/risk";

export default function Customer() {
  const { tenant, id } = useParams();
  const cid = decodeURIComponent(id);
  const c = useLoad(() => I2C.customer(tenant, cid), [tenant, cid]);
  const d = c.data;
  if (c.error) return <div className="page"><ErrorNote error={c.error} /></div>;
  if (!d) return <div className="page"><Loading /></div>;
  const r = d.row;
  const ccy = r.currency;
  const days = (v) => (v === null || v === undefined ? "-" : `${Math.round(v)} days`);

  return (
    <div className="page wide">
      <p className="small"><Link href={`/t/${tenant}/customers`}>← Customers</Link></p>
      <div className="page-head">
        <div>
          <h1>{r.name}</h1>
          <p className="muted">{r.customerId}{r.segment ? ` · ${r.segment.replace("_", " ")}` : ""}{r.city ? ` · ${r.city}` : ""}</p>
        </div>
        <div className="bands">
          <div><span className="muted small">Churn risk</span><Band band={r.churnBand} score={r.churnScore} /></div>
          <div><span className="muted small">Credit risk</span><Band band={r.creditBand} score={r.creditScore} /></div>
        </div>
      </div>

      <div className="kpis">
        <Kpi label="12-month revenue"><Money cents={r.revenue12mCents} currency={ccy} short /></Kpi>
        <Kpi label="Exposure" hint={r.creditLimitCents ? `limit ${I2C.shortMoney(r.creditLimitCents, ccy)}` : "no credit limit set"}>
          <Money cents={r.exposureCents} currency={ccy} short />
        </Kpi>
        <Kpi label="Overdue" hint={d.overdue60Cents > 0 ? `${I2C.shortMoney(d.overdue60Cents, ccy)} over 60 days` : "nothing over 60 days"}>
          <Money cents={d.overdueCents} currency={ccy} short />
        </Kpi>
        <Kpi label="Last order" hint={d.medianOrderGapDays ? `usually every ${Math.round(d.medianOrderGapDays)} days` : ""}>
          {d.daysSinceLastOrder === null || d.daysSinceLastOrder === undefined ? "-" : `${d.daysSinceLastOrder} days ago`}
        </Kpi>
        <Kpi label="Days to pay" hint={`before: ${days(d.daysToPayPrior)}`}>{days(d.daysToPayRecent)}</Kpi>
      </div>

      <div className="split">
        <section>
          <h2>Why</h2>
          {d.churnSignals.length + d.creditSignals.length === 0 ? <p className="muted">{r.churnBand ? "No warning signs." : "Not scored yet."}</p> : null}
          {d.churnSignals.length > 0 ? <><h3>Churn</h3><Signals list={d.churnSignals} /></> : null}
          {d.creditSignals.length > 0 ? <><h3>Credit</h3><Signals list={d.creditSignals} /></> : null}
          <h2>What to do</h2>
          <ul className="actions-list">{d.actions.map((a) => <li key={a}>{a}</li>)}</ul>
        </section>
        <section>
          <h2>Orders</h2>
          <OrdersChart months={d.monthlyOrdersCents} currency={ccy} />
          <CheckOrder tenant={tenant} customerId={r.customerId} currency={ccy} />
        </section>
      </div>

      <h2>Orders waiting and recent decisions</h2>
      {d.orders.length === 0 ? <p className="muted">No orders recorded.</p> : (
        <table>
          <thead><tr><th>Order</th><th>Date</th><th className="n">Amount</th><th>Status</th><th>Decision</th></tr></thead>
          <tbody>
            {d.orders.map((o) => (
              <tr key={o.orderId}>
                <td className="mono">{o.orderId}</td>
                <td>{o.orderDate}</td>
                <td className="n"><Money cents={o.amountCents} currency={o.currency} /></td>
                <td><Badge status={o.status} />{o.decidedBy ? <div className="muted small">by {o.decidedBy}</div> : null}</td>
                <td>
                  {o.decision ? <div className="small">{[...o.decision.reasons.slice(0, 2), ...o.decision.conditions].join(" · ")}</div> : null}
                  <OverrideForm tenant={tenant} order={o} onDone={c.reload} />
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}

      <h2>Open invoices</h2>
      {d.openInvoices.length === 0 ? <p className="muted">Nothing open.</p> : (
        <table className="compact">
          <thead><tr><th>Invoice</th><th>Date</th><th>Due</th><th className="n">Open</th></tr></thead>
          <tbody>
            {d.openInvoices.map((i) => (
              <tr key={i.invoiceId}>
                <td className="mono">{i.invoiceId} · <Original kind="invoices" id={i.invoiceId} /></td><td>{i.invoiceDate}</td>
                <td>{i.dueDate}{i.dueDate < new Date().toISOString().slice(0, 10) ? <span className="badge bad" style={{ marginLeft: 6 }}>overdue</span> : null}</td>
                <td className="n"><Money cents={i.openCents} currency={i.currency} /></td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </div>
  );
}

function Signals({ list }) {
  return (
    <ul className="signals">
      {list.map((s) => (
        <li key={s.code}>
          <span className="weight" title="How much this adds to the score">+{s.weight.toFixed(1)}</span> {s.detail}
        </li>
      ))}
    </ul>
  );
}

/** What-if: would a new order of this size be approved today? Nothing is created. */
function CheckOrder({ tenant, customerId, currency }) {
  const [amount, setAmount] = useState("");
  const [result, setResult] = useState(null);
  const [error, setError] = useState(null);
  const [busy, setBusy] = useState(false);
  const check = async (e) => {
    e.preventDefault();
    setBusy(true); setError(null);
    try { setResult(await I2C.checkOrder(tenant, customerId, amount)); } catch (err) { setError(err); setResult(null); } finally { setBusy(false); }
  };
  return (
    <form className="approve" onSubmit={check}>
      <h3>Check a new order</h3>
      <p className="muted small">The same decision the credit-risk agent would make for an order of this size today. Nothing is created.</p>
      <div className="row">
        <label>Order amount ({currency})
          <input value={amount} onChange={(e) => setAmount(e.target.value)} inputMode="decimal" placeholder={currency === "INR" ? "2,50,000" : "25,000"} />
        </label>
        <button type="submit" disabled={busy || !amount.trim()}>{busy ? "Checking…" : "Check"}</button>
      </div>
      <ErrorNote error={error} />
      <DecisionCard d={result} currency={currency} />
    </form>
  );
}
