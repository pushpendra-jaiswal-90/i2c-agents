"use client";

import { useState } from "react";
import { useParams } from "next/navigation";
import { Target } from "@/lib/api";
import { ErrorNote, Loading, useLoad } from "@/components/ui";
import { Act, Can, Empty, Status, words } from "@/components/target";

/** Customer memory: facts the agents may rely on (payer names, remittance habits, contacts, legal hold).
  * Anyone can suggest a fact; a second person approves it before an agent uses it. */
export default function CustomerMemory() {
  const { tenant } = useParams();
  const [status, setStatus] = useState("pending");
  const [customer, setCustomer] = useState("");
  const m = useLoad(() => Target.memory(tenant, customer || undefined, status || undefined), [tenant, status, customer]);
  const keys = Target.factKeys();
  const [form, setForm] = useState({ customer: "", key: keys[0], value: "" });
  const rows = m.data || [];
  return (
    <div className="page">
      <div className="page-head"><div>
        <h1>Customer memory</h1>
        <p className="muted">What the agents know about each customer. A suggested fact is used only after someone else approves it.
          A legal hold stops every reminder and message to that customer.</p>
      </div></div>
      <ErrorNote error={m.error} />
      <div className="row">
        <div className="chips">{["pending", "approved", "rejected", "superseded", ""].map((s) => (
          <button key={s} className={status === s ? "chip active" : "chip"} onClick={() => setStatus(s)}>{s || "all"}</button>))}</div>
        <input placeholder="Customer id" value={customer} onChange={(e) => setCustomer(e.target.value.trim())} aria-label="Filter by customer" />
      </div>
      {!m.data ? <Loading /> : rows.length === 0 ? <Empty>No facts here.</Empty> : (
        <table>
          <thead><tr><th>Customer</th><th>Fact</th><th>Value</th><th className="n">Version</th><th>Source</th><th>Suggested by</th><th>Status</th><th /></tr></thead>
          <tbody>{rows.map((x) => (
            <tr key={x.id}>
              <td>{x.customerId}</td><td>{words(x.key)}</td><td>{x.key === "legal_hold" ? <span className="badge bad">{x.value}</span> : x.value}</td>
              <td className="n">{x.version}</td><td>{words(x.source)}</td><td>{x.suggestedBy} <span className="muted">{x.suggestedAt}</span></td>
              <td><Status value={x.status} />{x.decidedBy && <span className="muted"> {x.decidedBy}</span>}</td>
              <td>{x.status === "pending" && <Can perm="memory.approve"><div className="row">
                <Act label="Approve" kind="primary" run={() => Target.decideFact(tenant, x.id, "approve")} after={m.reload} />
                <Act label="Reject" run={() => Target.decideFact(tenant, x.id, "reject")} after={m.reload} /></div></Can>}</td>
            </tr>))}</tbody>
        </table>
      )}
      <Can perm="memory.suggest">
        <section className="panel">
          <h2>Suggest a fact</h2>
          <div className="row">
            <label>Customer id <input value={form.customer} onChange={(e) => setForm({ ...form, customer: e.target.value })} /></label>
            <label>Fact <select value={form.key} onChange={(e) => setForm({ ...form, key: e.target.value })}>
              {keys.map((k) => <option key={k} value={k}>{words(k)}</option>)}</select></label>
            <label>Value <input value={form.value} onChange={(e) => setForm({ ...form, value: e.target.value })} /></label>
            <Act label="Suggest" kind="primary" disabled={!form.customer || !form.value}
              run={() => Target.suggestFact(tenant, form.customer.trim(), form.key, form.value)} after={() => { setForm({ ...form, value: "" }); m.reload(); }} />
          </div>
        </section>
      </Can>
    </div>
  );
}
