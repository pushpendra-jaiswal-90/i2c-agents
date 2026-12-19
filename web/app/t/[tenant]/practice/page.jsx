"use client";

import { FxReport, useDemoFx } from "@/components/fx-report";
import { useWorkspace } from "@/components/workspace";
import AgentReport from "@/components/agent-report";
import Original from "@/components/original";

import { useState } from "react";
import { useParams } from "next/navigation";
import { VoiceProfile, Clone, languages } from "@/components/voice-profile";
import Memo from "@/components/memo";
import { I2C, Target } from "@/lib/api";
import { ErrorNote, Kpi, Loading, useLoad } from "@/components/ui";
import { Act, Can, Empty, Status, money, readFile, words } from "@/components/target";

/** Practice edition: a CA, CS or law firm's fees. Who owes what, money that came in, bills, polite follow-ups to copy
  * into WhatsApp or email, clients, and TDS checked against Form 26AS. Amounts are in paise. */
const views = [["today", "Today"], ["money", "Money in"], ["bills", "Bills"], ["follow", "Follow up"], ["clients", "Clients"], ["tds", "TDS"]];
const inr = (p) => money(p, "INR");

export default function Practice() {
  const { tenant } = useParams();
  const [view, setView] = useState("today");
  const {demo}=useWorkspace();
  const fx=useDemoFx(tenant,false,!!demo);
  const sections=demo ? [...views,["fx","Mixed currencies · DuckDB"],["agents","Agents · Shadow"]] : views;
  return (
    <div className="page">
      <div className="page-head"><div>
        <h1>Fees and collections</h1>
        <p className="muted">You choose when to send reminders. Every receipt you record is in the audit log.</p>
      </div></div>
      <div className="chips" role="tablist">{sections.map(([k, l]) => (
        <button key={k} role="tab" aria-selected={view === k} className={view === k ? "chip active" : "chip"} onClick={() => setView(k)}>{l}</button>))}</div>
      {view === "agents" && <AgentReport fx={fx}/> }
      {view === "fx" && <FxReport fx={fx}/> }
      {view === "today" && <Today tenant={tenant} go={setView} />}
      {view === "money" && <MoneyIn tenant={tenant} />}
      {view === "bills" && <Bills tenant={tenant} />}
      {view === "follow" && <FollowUp key={tenant} tenant={tenant} />}
      {view === "clients" && <Clients tenant={tenant} />}
      {view === "tds" && <Tds tenant={tenant} />}
    </div>
  );
}

function Today({ tenant, go }) {
  const d = useLoad(() => Target.practice(tenant, "today"), [tenant]);
  if (d.error) return <ErrorNote error={d.error} />;
  if (!d.data) return <Loading />;
  const x = d.data;
  return <>
    <div className="kpis">
      <Kpi label="Owed to you" hint={`${x.openBills} open bills`}>{inr(x.owedPaise)}</Kpi>
      <Kpi label="Overdue" hint={`${x.overdueBills} bills`}>{inr(x.overduePaise)}</Kpi>
      <Kpi label="Received this month">{inr(x.receivedThisMonthPaise)}</Kpi>
      <Kpi label="TDS this month">{inr(x.tdsThisMonthPaise)}</Kpi>
      <Kpi label="TDS missing in 26AS">{inr(x.tdsShortfallPaise)}</Kpi>
    </div>
    {x.receiptsToCheck > 0 && <p className="note warn">{x.receiptsToCheck} receipts need you to say who paid. <button className="secondary" onClick={() => go("money")}>Open money in</button></p>}
    <section className="panel">
      <h2>Oldest overdue</h2>
      {x.oldest.length === 0 ? <Empty>Nothing overdue.</Empty> : (
        <table><thead><tr><th>Bill</th><th>Client</th><th className="n">Days late</th><th className="n">Outstanding</th></tr></thead>
          <tbody>{x.oldest.map((b) => <tr key={b.billId}><td>{b.billId} · <Original kind="practice/bills" id={b.billId} /></td><td>{b.client}</td><td className="n">{b.daysLate}</td><td className="n">{inr(b.outstandingPaise)}</td></tr>)}</tbody></table>
      )}
    </section>
  </>;
}

function MoneyIn({ tenant }) {
  const [status, setStatus] = useState("needs_review");
  const r = useLoad(() => Target.practice(tenant, "receipts", status || undefined), [tenant, status]);
  const clients = useLoad(() => Target.practice(tenant, "clients"), [tenant]);
  const [open, setOpen] = useState(null);
  const [result, setResult] = useState(null);
  const upload = async (e) => {
    const f = e.target.files[0]; if (!f) return;
    const { content } = await readFile(f);
    try { setResult(await Target.importStatement(tenant, f.name, content)); r.reload(); } catch (err) { setResult({ error: err.message }); }
    e.target.value = "";
  };
  const rows = r.data || [];
  return <>
    <ErrorNote error={r.error} />
    <Can perm="practice.work">
      <section className="panel">
        <h2>Import a bank statement</h2>
        <p className="muted">CSV or Excel export from your bank. Credits from known clients are matched to their bills; the rest wait here.</p>
        <input type="file" accept=".csv,.txt,.xlsx" onChange={upload} aria-label="Bank statement" />
        {result && (result.error ? <p className="note bad">{result.error}</p> :
          <p className="muted">{result.credits} credits: {result.recorded} recorded, {result.toCheck} to check, {result.advances} advances, {result.duplicates} already imported.</p>)}
      </section>
    </Can>
    <div className="chips">{["needs_review", "recorded", "advance", ""].map((s) => (
      <button key={s} className={status === s ? "chip active" : "chip"} onClick={() => setStatus(s)}>{s ? words(s) : "all"}</button>))}</div>
    {!r.data ? <Loading /> : rows.length === 0 ? <Empty>No receipts here.</Empty> : (
      <table><thead><tr><th>Date</th><th className="n">Amount</th><th>Narration</th><th>Bank ref</th><th>Client</th><th>Status</th><th /></tr></thead>
        <tbody>{rows.map((x) => (
          <tr key={x.id}><td>{x.valueDate}</td><td className="n">{inr(x.amountPaise)}</td><td>{x.narration}</td><td>{x.bankRef} · <Original kind="practice/receipts" id={x.id} /></td><td>{x.clientId || "-"}</td>
            <td><Status value={x.status} />{x.reason && <span className="muted"> {x.reason}</span>}</td>
            <td>{x.status !== "recorded" && <Can perm="practice.work"><button className="secondary" onClick={() => setOpen(x)}>Record</button></Can>}</td></tr>))}</tbody></table>
    )}
    {open && <Allocate tenant={tenant} receipt={open} clients={clients.data || []} onDone={() => { setOpen(null); r.reload(); }} />}
  </>;
}

function Allocate({ tenant, receipt, clients, onDone }) {
  const [clientId, setClientId] = useState(receipt.clientId || "");
  const bills = useLoad(() => clientId ? Target.practice(tenant, "bills", "open", clientId) : Promise.resolve([]), [tenant, clientId]);
  const [split, setSplit] = useState({});
  const list = bills.data || [];
  // Suggest: oldest bill first, cash up to what is due, TDS as expected on the bill.
  let left = receipt.amountPaise;
  const suggested = Object.fromEntries(list.slice().sort((a, b) => a.billDate.localeCompare(b.billDate)).map((b) => {
    const cash = Math.max(0, Math.min(left, b.cashDuePaise ?? b.outstandingPaise)); left -= cash;
    return [b.id, { cash, tds: cash > 0 ? Math.max(0, b.tdsExpectedPaise - b.tdsBookedPaise) : 0 }];
  }));
  const val = (id, k) => (split[id] && split[id][k] !== undefined ? split[id][k] : (suggested[id] || {})[k] || 0);
  const totalCash = list.reduce((a, b) => a + Number(val(b.id, "cash")), 0);
  return (
    <section className="panel">
      <h2>Record {inr(receipt.amountPaise)} from {receipt.valueDate}</h2>
      <label>Client <select value={clientId} onChange={(e) => { setClientId(e.target.value); setSplit({}); }}>
        <option value="">Choose…</option>{clients.map((c) => <option key={c.id} value={c.id}>{c.name}</option>)}</select></label>
      {clientId && (!bills.data ? <Loading /> : list.length === 0 ? <Empty>No open bills: this will be kept as an advance.</Empty> : (
        <table><thead><tr><th>Bill</th><th>Service</th><th className="n">Outstanding</th><th className="n">Cash (₹)</th><th className="n">TDS (₹)</th></tr></thead>
          <tbody>{list.map((b) => (
            <tr key={b.id}><td>{b.id} · <Original kind="practice/bills" id={b.id} /></td><td>{b.service}</td><td className="n">{inr(b.outstandingPaise)}</td>
              {["cash", "tds"].map((k) => <td key={k} className="n"><input type="number" min="0" step="0.01" aria-label={`${k} for ${b.id}`} value={val(b.id, k) / 100}
                onChange={(e) => setSplit({ ...split, [b.id]: { ...suggested[b.id], ...split[b.id], [k]: Math.round(Number(e.target.value) * 100) } })} /></td>)}</tr>))}</tbody></table>
      ))}
      {clientId && totalCash !== receipt.amountPaise && list.length > 0 && <p className="muted">Cash allocated {inr(totalCash)}; the rest ({inr(receipt.amountPaise - totalCash)}) is kept as an advance.</p>}
      <div className="row">
        <Act label="Record" kind="primary" disabled={!clientId}
          run={() => Target.allocate(tenant, receipt.id, clientId, list.map((b) => ({ billId: b.id, cashPaise: Number(val(b.id, "cash")), tdsPaise: Number(val(b.id, "tds")) }))
            .filter((a) => a.cashPaise > 0 || a.tdsPaise > 0))} after={onDone} />
        <button className="secondary" onClick={onDone}>Cancel</button>
      </div>
    </section>
  );
}

function Bills({ tenant }) {
  const [status, setStatus] = useState("open");
  const b = useLoad(() => Target.practice(tenant, "bills", status || undefined), [tenant, status]);
  const clients = useLoad(() => Target.practice(tenant, "clients"), [tenant]);
  const services = Target.services();
  const [form, setForm] = useState({ clientId: "", service: services[0], fee: "", billDate: "", terms: 15 });
  const client = (clients.data || []).find((c) => c.id === form.clientId);
  const fig = form.fee ? Target.billFigures(Math.round(Number(form.fee) * 100), client ? client.deductsTds : false) : null;
  const rows = b.data || [];
  return <>
    <ErrorNote error={b.error} />
    <div className="chips">{["open", "paid", "written_off", ""].map((s) => (
      <button key={s} className={status === s ? "chip active" : "chip"} onClick={() => setStatus(s)}>{s ? words(s) : "all"}</button>))}</div>
    {!b.data ? <Loading /> : rows.length === 0 ? <Empty>No bills here.</Empty> : (
      <table><thead><tr><th>Bill</th><th>Client</th><th>Service</th><th>Due</th><th className="n">Total</th><th className="n">TDS expected</th><th className="n">Received</th><th className="n">Outstanding</th><th>Status</th><th /></tr></thead>
        <tbody>{rows.map((x) => (
          <tr key={x.id}><td>{x.id} · <Original kind="practice/bills" id={x.id} /></td><td>{x.client}</td><td>{words(x.service)}</td><td>{x.dueDate}{x.daysLate > 0 && <span className="badge warn"> {x.daysLate}d late</span>}</td>
            <td className="n">{inr(x.totalPaise)}</td><td className="n">{inr(x.tdsExpectedPaise)}</td><td className="n">{inr(x.receivedPaise + x.tdsBookedPaise)}</td>
            <td className="n">{inr(x.outstandingPaise)}</td><td><Status value={x.status} /></td>
            <td>{x.status === "open" && <Can perm="practice.write_off"><Act label="Write off" confirm={`Write off ${inr(x.outstandingPaise)} on ${x.id}?`}
              run={() => { const why = window.prompt("Reason for the write-off"); if (!why) throw new Error("A reason is needed"); return Target.writeOff(tenant, x.id, why); }} after={b.reload} /></Can>}</td></tr>))}</tbody></table>
    )}
    <Can perm="practice.work">
      <section className="panel">
        <h2>Raise a bill</h2>
        <div className="row">
          <label>Client <select value={form.clientId} onChange={(e) => setForm({ ...form, clientId: e.target.value })}>
            <option value="">Choose…</option>{(clients.data || []).map((c) => <option key={c.id} value={c.id}>{c.name}</option>)}</select></label>
          <label>Service <select value={form.service} onChange={(e) => setForm({ ...form, service: e.target.value })}>{services.map((s) => <option key={s} value={s}>{words(s)}</option>)}</select></label>
          <label>Fee before GST (₹) <input type="number" min="0" step="1" value={form.fee} onChange={(e) => setForm({ ...form, fee: e.target.value })} /></label>
          <label>Bill date <input type="date" value={form.billDate} onChange={(e) => setForm({ ...form, billDate: e.target.value })} /></label>
          <label>Days to pay <input type="number" min="0" max="180" value={form.terms} onChange={(e) => setForm({ ...form, terms: e.target.value })} /></label>
        </div>
        {fig && <p className="muted">GST {inr(fig.gst)} · total {inr(fig.total)} · TDS the client may deduct {inr(fig.tds)} · cash to expect {inr(fig.expected)}</p>}
        <Act label="Raise bill" kind="primary" disabled={!form.clientId || !form.fee}
          run={() => Target.addBill(tenant, form.clientId, form.service, Math.round(Number(form.fee) * 100), form.billDate || undefined, Number(form.terms))}
          after={() => { setForm({ ...form, fee: "" }); b.reload(); }} />
      </section>
    </Can>
  </>;
}

function PracticeContact({tenant,x,enrolled}) {
  const [language,setLanguage]=useState("English");
  const [consent,setConsent]=useState(false);
  const number=x.phone.replace(/[ ()-]/g,"").replace(/^([6-9]\d{9})$/,"+91$1");
  const valid=/^\+?[1-9]\d{7,14}$/.test(number);
  const level=x.tone==="final"?5:x.tone==="firm"?3:x.count?2:1;
  return <>
    {x.email && <a className="button" href={"mailto:"+encodeURIComponent(x.email)+"?subject=Fee%20reminder&body="+encodeURIComponent(x.text)}>Open email app</a>}
    {valid ? <details>
      <summary>WhatsApp and voice memo</summary>
      <label><input type="checkbox" checked={consent} onChange={e=>setConsent(e.target.checked)}/> This client agreed to WhatsApp reminders at {number}</label>
      {consent && <>
        <a className="button" target="_blank" rel="noopener noreferrer" href={"https://wa.me/"+number.replace(/^\+/,"")+"?text="+encodeURIComponent(x.text)}>Open WhatsApp</a>
        {enrolled && <>
          <label>Voice language<select value={language} onChange={e=>setLanguage(e.target.value)}>{languages.map(l=><option key={l}>{l}</option>)}</select></label>
          <Clone key={language+level} tenant={tenant} language={language} level={level} phone={number} text={x.text} shareable/>
        </>}
        <Memo phone={number} text={x.text}/>
      </>}
    </details> : <p>Add a mobile number for WhatsApp reminders.</p>}
  </>;
}

function FollowUp({ tenant }) {
  const profile=useLoad(()=>I2C.voiceStatus(tenant),[tenant]);
  const f = useLoad(() => Target.practice(tenant, "follow-up"), [tenant]);
  const [promise, setPromise] = useState({});
  const copy = async (x) => {
    await navigator.clipboard.writeText(x.text);
    await Target.copied(tenant, x.clientId, x.tone, x.text);
    f.reload();
    return { result: "Copied. Paste it into WhatsApp or email." };
  };
  const rows = f.data || [];
  return <>
    <details onToggle={e=>{if(!e.currentTarget.open) profile.reload();}}>
      <summary>My voice</summary><VoiceProfile tenant={tenant}/>
    </details>
    <ErrorNote error={f.error} />
    {!f.data ? <Loading /> : rows.length === 0 ? <Empty>No one is late. Nothing to follow up.</Empty> : rows.map((x) => (
      <div key={x.clientId} className="card">
        <div className="row spread">
          <strong>{x.client}</strong>
          <span>{inr(x.dueCents)} · {x.daysLate} days late · <span className="badge neutral">{words(x.tone)}</span>
            {x.promised && <span className="badge good"> promised {x.promised}</span>}</span>
        </div>
        <p className="muted">Bills {x.bills.join(", ")}{x.lastReminder && <> · last reminder {x.lastReminder}</>}{x.email && <> · {x.email}</>}{x.phone && <> · {x.phone}</>}</p>
        <p>{x.count} confirmed reminders {x.recent && " · Wait 24 hours before following up."}</p>
        {!x.paused && <pre className="letter">{x.text}</pre>}
        <Can perm="practice.work">
          <div className="row">
            {!x.paused && <>
              <Act label="Copy reminder" kind="primary" run={() => copy(x)} />
              <PracticeContact key={x.clientId+x.phone+x.count} tenant={tenant} x={x} enrolled={profile.data?.configured && profile.data?.enrolled}/>
              <Act label="I sent it" confirm="Record this reminder as sent?" run={()=>Target.confirmReminder(tenant,x.clientId,x.tone,x.text)} after={f.reload}/>
            </>}
            <label>Promised date <input type="date" value={(promise[x.clientId] || {}).date || ""} onChange={(e) => setPromise({ ...promise, [x.clientId]: { ...promise[x.clientId], date: e.target.value } })} /></label>
            <label>Amount (₹) <input type="number" min="0" value={(promise[x.clientId] || {}).amount ?? x.dueCents / 100} onChange={(e) => setPromise({ ...promise, [x.clientId]: { ...promise[x.clientId], amount: e.target.value } })} /></label>
            <Act label="Record promise" disabled={!(promise[x.clientId] || {}).date}
              run={() => Target.promise(tenant, x.clientId, promise[x.clientId].date, Math.round(Number(promise[x.clientId].amount ?? x.dueCents / 100) * 100), undefined)} after={f.reload} />
          </div>
        </Can>
      </div>
    ))}
  </>;
}

function Clients({ tenant }) {
  const c = useLoad(() => Target.practice(tenant, "clients"), [tenant]);
  const [form, setForm] = useState({ name: "", pan: "", gstin: "", email: "", phone: "", deductsTds: true });
  const problems = form.name || form.pan || form.gstin ? Array.from(Target.clientProblems(form.name, form.pan, form.gstin)) : [];
  const rows = c.data || [];
  return <>
    <ErrorNote error={c.error} />
    {!c.data ? <Loading /> : rows.length === 0 ? <Empty>No clients yet.</Empty> : (
      <table><thead><tr><th>Client</th><th>PAN</th><th>GSTIN</th><th>Contact</th><th>Pays as</th><th>Deducts TDS</th><th className="n">Open bills</th><th className="n">Owed</th></tr></thead>
        <tbody>{rows.map((x) => (
          <tr key={x.id}><td>{x.name}</td><td>{x.pan || "-"}</td><td>{x.gstin || "-"}</td><td>{x.email || ""} {x.phone || ""}</td>
            <td className="muted">{(x.payerNames || []).join(", ")}</td><td>{x.deductsTds ? "yes" : "no"}</td><td className="n">{x.openBills}</td><td className="n">{inr(x.owedPaise)}</td></tr>))}</tbody></table>
    )}
    <Can perm="practice.work">
      <section className="panel">
        <h2>Add a client</h2>
        <div className="row">
          {[["name", "Name"], ["pan", "PAN"], ["gstin", "GSTIN"], ["email", "Email"], ["phone", "Phone"]].map(([k, l]) => (
            <label key={k}>{l} <input value={form[k]} onChange={(e) => setForm({ ...form, [k]: k === "pan" || k === "gstin" ? e.target.value.toUpperCase() : e.target.value })} /></label>))}
          <label><input type="checkbox" checked={form.deductsTds} onChange={(e) => setForm({ ...form, deductsTds: e.target.checked })} /> Deducts TDS</label>
        </div>
        {problems.length > 0 && <ul className="note warn">{problems.map((p) => <li key={p}>{p}</li>)}</ul>}
        <Act label="Add client" kind="primary" disabled={!form.name || problems.length > 0}
          run={() => Target.addClient(tenant, form.name.trim(), form.pan, form.gstin, form.email, form.phone, form.deductsTds)}
          after={() => { setForm({ name: "", pan: "", gstin: "", email: "", phone: "", deductsTds: true }); c.reload(); }} />
      </section>
    </Can>
  </>;
}

function Tds({ tenant }) {
  const t = useLoad(() => Target.practice(tenant, "tds"), [tenant]);
  const clients = useLoad(() => Target.practice(tenant, "clients"), [tenant]);
  const [map, setMap] = useState({});
  const [result, setResult] = useState(null);
  const upload = async (e) => {
    const f = e.target.files[0]; if (!f) return;
    const { content } = await readFile(f);
    try { setResult(await Target.import26AS(tenant, f.name, content)); t.reload(); } catch (err) { setResult({ error: err.message }); }
    e.target.value = "";
  };
  const rec = t.data ? t.data.reconciliation || [] : [];
  const unmapped = t.data ? t.data.unmapped || [] : [];
  return <>
    <ErrorNote error={t.error} />
    <Can perm="practice.work">
      <section className="panel">
        <h2>Import Form 26AS</h2>
        <p className="muted">The text or CSV export from TRACES. Deductors are matched to clients by TAN once you map them.</p>
        <input type="file" accept=".txt,.csv" onChange={upload} aria-label="Form 26AS file" />
        {result && (result.error ? <p className="note bad">{result.error}</p> : <p className="muted">{result.rows} rows, {result.added} new.</p>)}
      </section>
    </Can>
    {unmapped.length > 0 && <section className="panel">
      <h2>Deductors to map</h2>
      <table><thead><tr><th>TAN</th><th>Name in 26AS</th><th className="n">TDS</th><th>Client</th></tr></thead>
        <tbody>{unmapped.map((u) => (
          <tr key={u.tan}><td>{u.tan}</td><td>{u.name}</td><td className="n">{inr(u.tdsPaise)}</td>
            <td><Can perm="practice.work"><div className="row"><select value={map[u.tan] || ""} onChange={(e) => setMap({ ...map, [u.tan]: e.target.value })} aria-label={`Client for ${u.tan}`}>
              <option value="">Choose…</option>{(clients.data || []).map((c) => <option key={c.id} value={c.id}>{c.name}</option>)}</select>
              <Act label="Map" disabled={!map[u.tan]} run={() => Target.mapDeductor(tenant, u.tan, map[u.tan])} after={t.reload} /></div></Can></td></tr>))}</tbody></table>
    </section>}
    {!t.data ? <Loading /> : rec.length === 0 ? <Empty>No TDS booked or imported yet.</Empty> : (
      <table><thead><tr><th>Client</th><th>Quarter</th><th className="n">In your books</th><th className="n">In 26AS</th><th className="n">Shortfall</th><th>Status</th></tr></thead>
        <tbody>{rec.map((x) => (
          <tr key={x.clientId + x.quarter}><td>{x.client}</td><td>{x.quarter}</td><td className="n">{inr(x.booksPaise)}</td><td className="n">{inr(x.form26asPaise)}</td>
            <td className="n">{x.shortfallPaise > 0 ? <span className="badge bad">{inr(x.shortfallPaise)}</span> : "-"}</td>
            <td><Tone status={x.status} /></td></tr>))}</tbody></table>
    )}
  </>;
}

function Tone({ status }) {
  return <span className={`badge ${status === "matched" ? "good" : status === "short" ? "warn" : "bad"}`}>{status}</span>;
}
