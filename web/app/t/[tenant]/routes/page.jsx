"use client";

import { useState } from "react";
import { useParams, usePathname } from "next/navigation";
import { I2C } from "@/lib/api";
import { ActionLog, Badge, ErrorNote, Money, useAction } from "@/components/ui";
import { useWorkspace } from "@/components/workspace";

const examples = [
  { label: "US → Russia, USD", fromCountry: "US", toCountry: "RU", currency: "USD", amount: "5,000", direction: "pay", counterpartyName: "OOO Volga Supplies" },
  { label: "US → Russia, to Sberbank", fromCountry: "US", toCountry: "RU", currency: "USD", amount: "5,000", direction: "pay", counterpartyName: "OOO Volga Supplies", counterpartyBankId: "SABRRUMMXXX" },
  { label: "India → Russia, INR", fromCountry: "IN", toCountry: "RU", currency: "INR", amount: "5,00,000", direction: "pay", counterpartyName: "OOO Volga Supplies" },
  { label: "US → Iran", fromCountry: "US", toCountry: "IR", currency: "USD", amount: "1,000", direction: "pay", counterpartyName: "Tehran Trading Co" },
  { label: "Germany → Ukraine (Crimea)", fromCountry: "DE", toCountry: "UA", currency: "EUR", amount: "1,000", direction: "pay", counterpartyName: "Sevastopol Port LLC", counterpartyRegion: "crimea" },
  { label: "US buyer pays India, USD", fromCountry: "US", toCountry: "IN", currency: "USD", amount: "2,000", direction: "collect", counterpartyName: "Brightline Retail Inc" },
  { label: "Germany → France, EUR", fromCountry: "DE", toCountry: "FR", currency: "EUR", amount: "20,000", direction: "pay", counterpartyName: "Lyon Emballages SAS" },
  { label: "India domestic, ₹10 lakh", fromCountry: "IN", toCountry: "IN", currency: "INR", amount: "10,00,000", direction: "pay", counterpartyName: "Shree Packaging" },
];
const blank = { fromCountry: "", toCountry: "", currency: "", amount: "", direction: "pay", counterpartyName: "", counterpartyBankId: "", counterpartyRegion: "", purpose: "", licenseRef: "" };
const tone = { available: "good", needs_review: "warn", needs_license: "warn", prohibited: "bad" };

export default function Routes() {
  const { tenant } = useParams();
  const direction=usePathname().endsWith("/collection-routes")?"collect":"pay";
  const [form, setForm] = useState({...blank,direction});
  const [answer, setAnswer] = useState(null);
  const act = useAction();
  const set = (k) => (e) => setForm({ ...form, [k]: e.target.value });
  const check = (f) => act.run("route", () => I2C.routes(tenant, f), setAnswer);
  return (
    <div className="page">
      <div className="page-head">
        <div>
          <h1>{direction==="pay"?"Vendor routes":"Collection routes"}</h1>
          <p className="muted">
            Which ways can a payment legally move between two countries? Every sanctions regime that applies (by each party's country and by the
            currency) is checked, the counterparty and its bank are screened, and each rail is shown as available, needing a compliance review,
            only under a license, prohibited, or not possible. An indirect route through a third-country bank is only ever a reviewed option with
            full payer, payee and destination data: routing a payment to hide where it goes is sanctions evasion.
          </p>
        </div>
      </div>
      <div className="chips">
        <span className="muted small">Examples:</span>
        {examples.filter(x=>x.direction===direction).map((x) => (
          <button key={x.label} className="secondary small" onClick={() => { const f = { ...blank, ...x }; setForm(f); check(f); }}>{x.label}</button>
        ))}
      </div>
      <form className="panel" onSubmit={(e) => { e.preventDefault(); check(form); }}>
        <div className="form-grid">
          <label>From (payer's country) <input value={form.fromCountry} onChange={set("fromCountry")} placeholder="US" maxLength={2} required /></label>
          <label>To (payee's country) <input value={form.toCountry} onChange={set("toCountry")} placeholder="RU" maxLength={2} required /></label>
          <label>Currency <input value={form.currency} onChange={set("currency")} placeholder="USD" maxLength={3} required /></label>
          <label>Amount <input value={form.amount} onChange={set("amount")} placeholder="5,000.00" required /></label>
          <label>Counterparty name <input value={form.counterpartyName} onChange={set("counterpartyName")} placeholder="to screen" /></label>
          <label>Counterparty bank BIC <input value={form.counterpartyBankId} onChange={set("counterpartyBankId")} placeholder="to screen" /></label>
          <label>Region <input value={form.counterpartyRegion} onChange={set("counterpartyRegion")} placeholder="crimea, donetsk ..." /></label>
          <label>Purpose <input value={form.purpose} onChange={set("purpose")} placeholder="goods, medicine, humanitarian ..." /></label>
          <label>License reference <input value={form.licenseRef} onChange={set("licenseRef")} placeholder="only if you hold one" /></label>
        </div>
        <button type="submit" disabled={!!act.busy}>{act.busy ? "Checking…" : "Check routes"}</button>
      </form>
      <ErrorNote error={act.error} />
      {answer ? <Answer a={answer} /> : null}
      {direction==="pay" && <ClearVendor tenant={tenant} />}
    </div>
  );
}

/** Vendors whose route needs a review or a license are left out of payment runs until compliance clears them here.
 *  A prohibited route cannot be cleared. */
function ClearVendor({ tenant }) {
  const { name, can } = useWorkspace();
  const [vendor, setVendor] = useState("");
  const [note, setNote] = useState("");
  const act = useAction();
  return (
    <form className="panel" onSubmit={(e) => { e.preventDefault(); act.run("clear", () => I2C.clearVendorRoute(tenant, vendor.trim(), name, note)); }}>
      <h2>Clear a vendor for payment runs</h2>
      <p className="muted small">
        Payment runs leave out vendors whose route needs a compliance review or a license (see "left out" when a run is proposed). Record what you
        checked to let them be paid for 90 days. Prohibited routes are never paid, whatever is recorded here.
      </p>
      <div className="form-grid">
        <label>Vendor id <input value={vendor} onChange={(e) => setVendor(e.target.value)} placeholder="V-..." required /></label>
        <label>What was checked <input value={note} onChange={(e) => setNote(e.target.value)} placeholder="screening result, license, purpose" required minLength={5} /></label>
        <label>Cleared by <strong>{name}</strong></label>
      </div>
      <button type="submit" disabled={!can("approver") || !!act.busy || note.trim().length < 5 || !vendor.trim()}>Clear vendor</button>
      <ErrorNote error={act.error} />
      <ActionLog result={act.result} onClose={act.clear} />
    </form>
  );
}

function Answer({ a }) {
  return (
    <>
      <div className={`note verdict ${tone[a.verdict] || ""}`}>
        <strong>{a.fromCountry} → {a.toCountry}, <Money cents={a.amountCents} currency={a.currency} />: {I2C.statusLabel(a.verdict)}.</strong> {a.summary}
      </div>
      <h2>Sanctions regimes that apply</h2>
      <table className="compact routes-table">
        <thead><tr><th>Regime</th><th>Why it applies</th><th>Finding</th><th /></tr></thead>
        <tbody>
          {a.regimes.map((g) => (
            <tr key={g.regime}>
              <td><strong>{g.name}</strong><div><Badge status={g.status} /></div></td>
              <td className="small">{g.appliesBecause}</td>
              <td className="small">{g.finding}</td>
              <td className="small"><a href={g.source} target="_blank" rel="noreferrer">source</a></td>
            </tr>
          ))}
        </tbody>
      </table>
      {a.screening.length > 0 ? (
        <>
          <h2>Screening</h2>
          <ul>{a.screening.map((h, i) => (
            <li key={i}><span className="mono">{h.value}</span> matches <strong>{h.listedAs}</strong>, listed by {h.regimes.join(", ")}{" "}
              {h.applies ? <span className="badge bad">binding here</span> : <span className="badge warn">listed elsewhere: secondary-sanctions risk</span>}</li>
          ))}</ul>
        </>
      ) : null}
      <h2>Rails</h2>
      <table className="routes-table">
        <thead><tr><th>Route</th><th>Status</th><th>Settles</th><th>Cost</th><th>Why / what it needs</th></tr></thead>
        <tbody>
          {a.routes.map((r) => (
            <tr key={r.rail}>
              <td><strong>{r.name}</strong>{a.recommended === r.rail ? <div className="badge good">recommended</div> : null}{r.processors.length ? <div className="small muted">via {r.processors.join(", ")}</div> : null}</td>
              <td><Badge status={r.status} /></td>
              <td className="small">{r.settlement}</td>
              <td className="small">{r.cost}</td>
              <td className="small"><ul>{r.reasons.map((x, i) => <li key={i}>{x}</li>)}</ul></td>
            </tr>
          ))}
        </tbody>
      </table>
      {a.requirements.length > 0 ? (<><h2>Paperwork and checks</h2><ul className="small">{a.requirements.map((x, i) => <li key={i}>{x}</li>)}</ul></>) : null}
      {a.notes.length > 0 ? (<><h2>Notes</h2><ul className="small">{a.notes.map((x, i) => <li key={i}>{x}</li>)}</ul></>) : null}
      <p className="muted small">Rules as of {a.rulesAsOf}. {a.disclaimer}</p>
    </>
  );
}
