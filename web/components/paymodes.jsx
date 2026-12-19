"use client";

import { I2C } from "@/lib/api";

/** The ways to pay one request, as the customer sees them. The QR code is SVG our own Rust service drew; it is shown as
 *  an image (never injected as markup). */
export function PayModes({ modes }) {
  if (!modes || modes.length === 0) return <p className="muted">No way to pay is open.</p>;
  return (
    <div className="paymodes">
      {modes.map((m, i) => (
        <div key={m.mode + (m.processor || "") + i} className="paymode">
          <div className="paymode-head">
            <strong>{m.title}</strong>
            {m.status !== "available" ? <span className={`badge ${I2C.statusTone(m.status)}`}>{I2C.statusLabel(m.status)}</span> : null}
          </div>
          <div className="muted small">Settles: {m.settlement}</div>
          {m.qrSvg ? <img className="qr" alt={`QR code for ${m.title}`} src={`data:image/svg+xml;utf8,${encodeURIComponent(m.qrSvg)}`} /> : null}
          <dl className="instr">
            {m.instructions.map((x) => (
              <div key={x.label}><dt>{x.label}</dt><dd className="mono">{x.value}</dd></div>
            ))}
          </dl>
          {m.link && m.link.startsWith("upi://") ? <a className="button" href={m.link}>Open in a UPI app</a> : null}
          {m.link && !m.link.startsWith("upi://") ? <a className="button" href={m.link}>Pay with {m.processor}</a> : null}
          {m.notes.length > 0 ? <ul className="small muted">{m.notes.map((n, j) => <li key={j}>{n}</li>)}</ul> : null}
        </div>
      ))}
    </div>
  );
}
