"use client";

import { useEffect, useState } from "react";
import { money, products, terms } from "@/components/market";

async function request(key, payload) {
  const response = await fetch("/api/quote", {
    method: payload ? "POST" : "GET", credentials: "omit", cache: "no-store",
    headers: { Authorization: "Bearer " + key, "Content-Type": "application/json" },
    body: payload ? JSON.stringify(payload) : undefined,
  });
  const data = await response.json();
  if (!response.ok) throw Error(data.message || "Invitation unavailable.");
  return data;
}

export default function Quote() {
  const [invite, setInvite] = useState(null);
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const [amount, setAmount] = useState("");
  const [sent, setSent] = useState(false);
  useEffect(() => {
    const key = location.hash.slice(1);
    request(key).then(data => setInvite({ ...data, key })).catch(e => setError(e.message));
  }, []);
  if (sent) return <div className="page"><h1>Quote submitted</h1><p>The company can now compare your offer. No funds have moved.</p></div>;
  if (!invite) return <div className="page">{error || "Checking invitation…"}</div>;
  const { kind, balance, currency, due, today, key } = invite;
  const refinance = kind === "refinance";
  const [whole, fraction = ""] = amount.split(".");
  const minor = Number(whole + fraction.padEnd(2, "0"));
  const valid = /^\d+(\.\d{1,2})?$/.test(amount) && Number.isSafeInteger(minor) && minor > 0 &&
    (refinance ? minor >= balance : minor < balance);
  async function submit(e) {
    e.preventDefault();
    if (!valid || busy) return;
    const form = new FormData(e.currentTarget);
    setBusy(true);
    try {
      await request(key, { amount: minor, validThrough: form.get("expiry"), repayment: form.get("repayment") || "" });
      history.replaceState(null, "", location.pathname);
      setSent(true);
    } catch (err) { setError(err.message); }
    finally { setBusy(false); }
  }
  return <div className="page" style={{maxWidth: 740}}>
    <span className="badge neutral">Private funder invitation</span>
    <h1>{products[kind]}</h1><p>{terms[kind]}</p>
    <div className="kpi"><div className="kpi-label">Outstanding balance · due {due}</div>
      <div className="kpi-value">{money(balance,currency)}</div></div>
    <form onSubmit={submit}>
      <h2>Indicative offer</h2>
      <div className="row">
        <label>{refinance ? "Total repayment" : "Net proceeds to supplier"} ({currency})
          <input required inputMode="decimal" value={amount} onChange={e => setAmount(e.target.value)} placeholder="0.00" /></label>
        <label>Valid through<input required type="date" name="expiry" min={today} /></label>
        {refinance && <label>Repayment date<input required type="date" name="repayment" min={today} /></label>}
      </div>
      <p>{valid ? (refinance ? "Financing cost " : "Discount ") + money(Math.abs(balance-minor),currency)
        : refinance ? "Enter at least the outstanding amount." : "Enter a positive amount below the balance."}</p>
      <p className="muted">Include all fees. {refinance ? "Repayment must follow both the original due date and offer expiry." : "Your offer must expire before the due date."} Each invitation accepts one quote.</p>
      {error && <p role="alert" className="note bad">{error}</p>}
      <button disabled={!valid || busy}>{busy ? "Sending…" : "Submit quote"}</button>
    </form>
  </div>;
}
