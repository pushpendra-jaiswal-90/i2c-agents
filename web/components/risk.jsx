"use client";

import { useState } from "react";
import { I2C } from "@/lib/api";
import { Badge, ErrorNote, Money, useAction, useName } from "@/components/ui";

/** A credit decision with its numbers, reasons and conditions. */
export function DecisionCard({ d, currency }) {
  if (!d) return null;
  return (
    <div className="decision">
      <div className="decision-head">
        <Badge status={d.decision} />
        <span className="muted small">credit score {d.creditScore.toFixed(2)} ({I2C.statusLabel(d.creditBand).toLowerCase()} risk)</span>
      </div>
      <div className="facts">
        <div><span>Order</span><Money cents={d.orderCents} currency={currency} /></div>
        <div><span>Exposure after the order</span><Money cents={d.exposureAfterCents} currency={currency} /></div>
        <div>
          <span>Credit limit (headroom)</span>
          {d.creditLimitCents ? (
            <span className="num">
              {I2C.formatMoney(d.creditLimitCents, currency)}{" "}
              <span className={d.headroomCents < 0 ? "neg" : "muted"}>({I2C.formatMoney(d.headroomCents, currency)})</span>
            </span>
          ) : <span className="muted">no limit set</span>}
        </div>
      </div>
      {d.reasons.length > 0 ? <ul className="reasons">{d.reasons.map((r) => <li key={r}>{r}</li>)}</ul> : null}
      {d.conditions.length > 0 ? <ul className="conditions">{d.conditions.map((r) => <li key={r}>{r}</li>)}</ul> : null}
    </div>
  );
}

/** A person releases, holds or asks prepayment for an order. Recorded with their name, through the credit-risk agent. */
export function OverrideForm({ tenant, order, onDone }) {
  const [person, setPerson] = useName("i2c.approver");
  const [status, setStatus] = useState(order.status === "held" || order.status === "prepay_requested" ? "approved" : "held");
  const act = useAction();
  const canChange = ["pending_credit", "held", "prepay_requested"].includes(order.status);
  if (!canChange) return null;
  return (
    <form className="row override" onSubmit={(e) => { e.preventDefault(); act.run("save", () => I2C.overrideOrder(tenant, order.orderId, status, person), onDone); }}>
      <label>Decision
        <select value={status} onChange={(e) => setStatus(e.target.value)}>
          {I2C.overrideStatuses().map((s) => <option key={s} value={s}>{I2C.statusLabel(s)}</option>)}
        </select>
      </label>
      <label>Your name
        <input value={person} onChange={(e) => setPerson(e.target.value)} placeholder="Credit manager" />
      </label>
      <button type="submit" disabled={!!act.busy}>{act.busy ? "Saving…" : "Record decision"}</button>
      <ErrorNote error={act.error} />
    </form>
  );
}

/** Monthly orders, last 12 rolling 30-day windows: one series, bars anchored to the baseline, hover for the value. */
export function OrdersChart({ months, currency }) {
  const [hover, setHover] = useState(null);
  if (!months || months.length === 0) return null;
  const w = 560, h = 150, pad = { l: 8, r: 8, t: 16, b: 22 };
  const max = Math.max(...months, 1);
  const step = (w - pad.l - pad.r) / months.length;
  const bw = Math.min(26, step - 6);
  const y = (v) => pad.t + (h - pad.t - pad.b) * (1 - v / max);
  const label = (i) => (i === months.length - 1 ? "last 30 d" : `${months.length - i}`);
  const barPath = (x, top, bottom) => {
    const r = Math.min(4, (bottom - top) / 2, bw / 2);
    if (bottom - top < 1) return "";
    return `M${x},${bottom} V${top + r} Q${x},${top} ${x + r},${top} H${x + bw - r} Q${x + bw},${top} ${x + bw},${top + r} V${bottom} Z`;
  };
  return (
    <figure className="chart">
      <figcaption className="muted small">Orders per 30 days, oldest on the left (hover a bar for the amount)</figcaption>
      <div className="chart-box">
        <svg viewBox={`0 0 ${w} ${h}`} role="img" aria-label="Orders per 30-day window over the last 12 windows">
          <line x1={pad.l} x2={w - pad.r} y1={h - pad.b} y2={h - pad.b} className="axis" />
          {months.map((v, i) => {
            const x = pad.l + i * step + (step - bw) / 2;
            return (
              <g key={i} onMouseEnter={() => setHover(i)} onMouseLeave={() => setHover(null)}>
                <rect x={pad.l + i * step} y={pad.t} width={step} height={h - pad.t - pad.b} fill="transparent" />
                <path d={barPath(x, y(v), h - pad.b)} className={hover === i ? "bar on" : "bar"} />
                <text x={x + bw / 2} y={h - 6} textAnchor="middle" className="tick">{label(i)}</text>
              </g>
            );
          })}
        </svg>
        {hover !== null ? (
          <div className="tooltip" style={{ left: `${((pad.l + hover * step + step / 2) / w) * 100}%` }}>
            {hover === months.length - 1 ? "Last 30 days" : `${months.length - hover} windows ago`}: <strong>{I2C.formatMoney(months[hover], currency)}</strong>
          </div>
        ) : null}
      </div>
      <details>
        <summary>Table</summary>
        <table className="compact">
          <tbody>
            {months.map((v, i) => (
              <tr key={i}><td>{i === months.length - 1 ? "Last 30 days" : `${(months.length - i - 1) * 30 + 1}–${(months.length - i) * 30} days ago`}</td><td className="n">{I2C.formatMoney(v, currency)}</td></tr>
            ))}
          </tbody>
        </table>
      </details>
    </figure>
  );
}
