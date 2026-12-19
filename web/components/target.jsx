"use client";

import { useState } from "react";
import { I2C } from "@/lib/api";
import { useWorkspace } from "@/components/workspace";

/** Shared bits for the control, exception and practice screens. Colours come from the theme's CSS variables only. */

export const money = (cents, ccy = "INR") => (cents === null || cents === undefined ? "-" : I2C.formatMoney(cents, ccy));
export const pct = (x, d = 1) => (x === null || x === undefined ? "-" : `${(x * 100).toFixed(d)}%`);
export const words = (s) => (s || "").replaceAll("_", " ");

/** Show children only to people with the permission (the API checks again). */
export function Can({ perm, children, otherwise = null }) {
  const w = useWorkspace();
  return w && w.has && w.has(perm) ? children : otherwise;
}

export function Tone({ tone = "neutral", children }) {
  return <span className={`badge ${tone}`}>{children}</span>;
}

const tones = {
  applied: "good", posted: "good", approved: "good", recorded: "good", matched: "good", intact: "good", sent: "good", proposed: "warn",
  open: "warn", needs_review: "warn", pending: "warn", held: "warn", sandbox: "neutral", suggested: "warn", shortfall: "bad",
  rejected: "bad", failed: "bad", blocked: "bad", disputed: "bad", suppressed_legal_hold: "bad", ignored: "neutral", superseded: "neutral",
};
export function Status({ value }) {
  return <Tone tone={tones[value] || "neutral"}>{words(value)}</Tone>;
}

/** A button that runs an async call and shows what happened next to it. */
export function Act({ label, run, after, confirm, kind = "secondary", disabled }) {
  const [busy, setBusy] = useState(false);
  const [msg, setMsg] = useState(null);
  const go = async () => {
    if (confirm && !window.confirm(confirm)) return;
    setBusy(true); setMsg(null);
    try {
      const r = await run();
      setMsg({ ok: true, text: r && r.result ? r.result : "Done" });
      if (after) await after(r);
    } catch (e) {
      setMsg({ ok: false, text: e.message || String(e) });
    } finally { setBusy(false); }
  };
  return (
    <span className="act">
      <button className={kind} onClick={go} disabled={busy || disabled}>{busy ? "Working…" : label}</button>
      {msg && <span className={msg.ok ? "muted" : "note bad"} role={msg.ok ? undefined : "alert"}> {msg.text}</span>}
    </span>
  );
}

/** Read a chosen file as text (or base64 for PDFs). */
export function readFile(file) {
  return new Promise((resolve, reject) => {
    const r = new FileReader();
    const binary = !file.name.match(/\.(csv|txt|eml|json|xml|tsv|sta|fin)$/i);
    r.onload = () => resolve(binary ? { content: String(r.result).split(",")[1], base64: true } : { content: String(r.result), base64: false });
    r.onerror = () => reject(r.error);
    if (binary) r.readAsDataURL(file); else r.readAsText(file);
  });
}

export function Empty({ children }) {
  return <p className="muted">{children}</p>;
}
