"use client";

import { Fragment, Suspense, useEffect, useState } from "react";
import { useRouter, useSearchParams } from "next/navigation";
import { I2C } from "@/lib/api";
import { ErrorNote, Loading, useLoad } from "@/components/ui";

const fields = [
  ["tenant", "Tenant", "acme-in"],
  ["agent", "Agent", "cash-application"],
  ["tool", "Tool", "post_application"],
  ["run", "Run id", "run-…"],
];
const tone = (r) => (r.decision !== "allowed" ? (r.reason === "approval_required" ? "warn" : "bad") : r.httpStatus >= 400 ? "bad" : "good");
const label = (r) => (r.decision !== "allowed" ? (r.reason === "approval_required" ? "Held for approval" : "Blocked") : r.httpStatus >= 400 ? `Error ${r.httpStatus}` : "Allowed");

export default function Page() {
  return (
    <Suspense fallback={<div className="page"><Loading /></div>}>
      <Trace />
    </Suspense>
  );
}

function Trace() {
  const router = useRouter();
  const sp = useSearchParams();
  const query = Object.fromEntries([...fields.map(([k]) => [k, sp.get(k) || ""]), ["problems", sp.get("problems") || ""], ["limit", sp.get("limit") || "200"]]);
  const key = JSON.stringify(query);
  const rows = useLoad(() => I2C.adminTrace(query), [key]);
  const [form, setForm] = useState(query);
  useEffect(() => setForm(query), [key]);
  const [open, setOpen] = useState(null);
  const set = (next) => {
    setForm({ ...query, ...next });
    const qs = Object.entries(next).filter(([k, v]) => v && !(k === "limit" && v === "200")).map(([k, v]) => `${k}=${encodeURIComponent(v)}`).join("&");
    router.replace(qs ? `?${qs}` : "?", { scroll: false });
  };

  return (
    <div className="page wide">
      <div className="page-head">
        <div>
          <h1>Audit trail</h1>
          <p className="muted">Every tool call an agent made through the MCP gateway, newest first: what was allowed, what was blocked, and what waited for a named approver. Times in UTC.</p>
        </div>
        <div className="actions"><button className="secondary" onClick={rows.reload}>Refresh</button></div>
      </div>
      <form className="row filters admin" onSubmit={(e) => { e.preventDefault(); set(form); }}>
        {fields.map(([k, l, ph]) => (
          <label key={k}>{l}
            <input value={form[k]} placeholder={ph} onChange={(e) => setForm({ ...form, [k]: e.target.value.trim() })} />
          </label>
        ))}
        <label>Show
          <select value={form.limit} onChange={(e) => set({ ...form, limit: e.target.value })}>
            <option value="50">Last 50</option><option value="200">Last 200</option><option value="1000">Last 1,000</option>
          </select>
        </label>
        <label className="check">
          <input type="checkbox" checked={form.problems === "1"} onChange={(e) => set({ ...form, problems: e.target.checked ? "1" : "" })} /> Blocked, held or failed only
        </label>
        <button type="submit" className="secondary">Filter</button>
        <button type="button" className="link" onClick={() => set({ limit: "200" })}>Clear</button>
      </form>
      <ErrorNote error={rows.error} />
      {rows.loading && !rows.data ? <Loading /> : null}
      {rows.data && rows.data.length === 0 ? <p className="muted">No calls match.</p> : null}
      {rows.data && rows.data.length > 0 ? (
        <table className="compact">
          <thead>
            <tr><th>Time</th><th>Tenant</th><th>Agent</th><th>Tool</th><th>Outcome</th><th>Run</th><th className="n">ms</th><th></th></tr>
          </thead>
          <tbody>
            {rows.data.map((r) => (
              <Fragment key={r.id}>
                <tr>
                  <td className="small nowrap">{r.at}</td>
                  <td className="small">{r.tenantId || ""}</td>
                  <td className="small">{r.agent || ""}</td>
                  <td className="small mono">{r.server}/{r.tool || ""}</td>
                  <td><span className={`badge ${tone(r)}`}>{label(r)}</span>{r.reason && r.decision === "allowed" ? null : r.reason && r.reason !== "approval_required" ? <span className="muted small"> {r.reason.replaceAll("_", " ")}</span> : null}</td>
                  <td className="small mono">{r.runId ? <button className="link" onClick={() => set({ run: r.runId, limit: "1000" })}>{r.runId}</button> : ""}</td>
                  <td className="n small">{r.latencyMs ?? ""}</td>
                  <td>{r.arguments ? <button className="link small" aria-expanded={open === r.id} onClick={() => setOpen(open === r.id ? null : r.id)}>{open === r.id ? "Hide" : "Arguments"}</button> : null}</td>
                </tr>
                {open === r.id ? (
                  <tr><td colSpan={8}><pre className="args">{pretty(r.arguments)}</pre></td></tr>
                ) : null}
              </Fragment>
            ))}
          </tbody>
        </table>
      ) : null}
    </div>
  );
}

function pretty(s) {
  try { return JSON.stringify(JSON.parse(s), null, 2); } catch { return s; }
}
