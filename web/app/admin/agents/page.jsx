"use client";

import Link from "next/link";
import { useState } from "react";
import { I2C } from "@/lib/api";
import { ErrorNote, Loading, Money, useLoad } from "@/components/ui";

const windows = [[24, "Last 24 hours"], [168, "Last 7 days"], [720, "Last 30 days"]];

export default function AgentsPage() {
  const [hours, setHours] = useState(168);
  const activity = useLoad(() => I2C.adminActivity(hours), [hours]);
  const policy = useLoad(() => I2C.adminPolicy(), []);
  const p = policy.data;

  return (
    <div className="page wide">
      <div className="page-head">
        <div>
          <h1>Agents and policy</h1>
          <p className="muted">How much each agent did per tenant, and what the gateway lets it do. The policy is read-only here: change policy.json on the gateway and restart it.</p>
        </div>
        <label className="inline">Window
          <select value={hours} onChange={(e) => setHours(Number(e.target.value))}>
            {windows.map(([h, l]) => <option key={h} value={h}>{l}</option>)}
          </select>
        </label>
      </div>

      <h2>Activity</h2>
      <ErrorNote error={activity.error} />
      {activity.loading && !activity.data ? <Loading /> : null}
      {activity.data && activity.data.length === 0 ? <p className="muted">No agent calls in this window.</p> : null}
      {activity.data && activity.data.length > 0 ? (
        <table className="compact">
          <thead>
            <tr><th>Agent</th><th>Tenant</th><th className="n">Tool calls</th><th className="n">Blocked</th><th className="n">Held for approval</th><th className="n">Errors</th><th className="n">Avg ms</th><th className="n">p95 ms</th><th>Last call</th></tr>
          </thead>
          <tbody>
            {activity.data.map((a) => {
              const trace = (extra = "") => `/admin/trace?agent=${encodeURIComponent(a.agent)}&tenant=${encodeURIComponent(a.tenantId)}${extra}`;
              return (
                <tr key={a.agent + a.tenantId}>
                  <td><Link href={trace()}>{a.agent}</Link></td>
                  <td>{a.tenantId}</td>
                  <td className="n">{a.calls.toLocaleString("en-IN")}</td>
                  <td className="n">{a.blocked ? <Link className="bad" href={trace("&problems=1")}>{a.blocked}</Link> : 0}</td>
                  <td className="n">{a.approvalHolds ? <Link href={trace("&problems=1")}>{a.approvalHolds}</Link> : 0}</td>
                  <td className="n">{a.errors ? <Link className="bad" href={trace("&problems=1")}>{a.errors}</Link> : 0}</td>
                  <td className="n">{Math.round(a.avgMs)}</td>
                  <td className="n">{Math.round(a.p95Ms)}</td>
                  <td className="small">{a.lastAt}</td>
                </tr>
              );
            })}
          </tbody>
        </table>
      ) : null}

      <h2>Approval thresholds</h2>
      <ErrorNote error={policy.error} />
      {policy.loading && !p ? <Loading /> : null}
      {p ? (
        <>
          <p className="muted small">A posting at or above the threshold stops until a named person approves it. Tools marked "always" need an approver whatever the amount. Source: {p.source}</p>
          <div className="kpis">
            {p.thresholds.map((t) => (
              <div className="kpi" key={t.currency}>
                <div className="kpi-label">{t.currency === "default" ? "Any other currency" : t.currency}</div>
                <div className="kpi-value">{t.currency === "default" ? (t.cents / 100).toLocaleString("en-IN") : <Money cents={t.cents} currency={t.currency} short />}</div>
              </div>
            ))}
          </div>
          <h2>What each agent may call</h2>
          <table className="compact">
            <thead><tr><th>Agent</th><th>Allowed tools</th><th>Needs a named approver</th></tr></thead>
            <tbody>
              {p.agents.map((a) => (
                <tr key={a.agent}>
                  <td className="nowrap"><strong>{a.agent}</strong></td>
                  <td>
                    <div className="chips">{a.allow.map((t) => <span key={t} className="chip mono">{t}</span>)}</div>
                  </td>
                  <td>
                    {a.alwaysApprove.length || a.aboveThreshold.length ? (
                      <div className="chips">
                        {a.alwaysApprove.map((t) => <span key={t} className="chip warn mono" title="every call">{t}: always</span>)}
                        {a.aboveThreshold.map((t) => <span key={t} className="chip mono" title="at or above the currency threshold">{t}: above threshold</span>)}
                      </div>
                    ) : <span className="muted">Not needed: moves no money</span>}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </>
      ) : null}
    </div>
  );
}
