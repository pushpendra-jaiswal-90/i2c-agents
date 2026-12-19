"use client";

import Link from "next/link";
import { useState } from "react";
import { useParams } from "next/navigation";
import { useWorkspace } from "@/components/workspace";
import { I2C } from "@/lib/api";
import { ActionLog, Amounts, Badge, ErrorNote, Loading, Money, useAction, useLoad } from "@/components/ui";

const severities = [
  ["", "All"],
  ["critical", "Critical"],
  ["high", "High"],
  ["medium", "Medium"],
];

/** Everything waiting on a person, most urgent first: approvals, unapplied cash, held orders, customers drifting away,
 *  old overdue balances, aging deductions, TDS due, vendors to verify. */
export default function Attention() {
  const { tenant } = useParams();
  const data = useLoad(() => I2C.attention(tenant), [tenant]);
  const [sev, setSev] = useState("");
  const [kind, setKind] = useState("");
  const { can } = useWorkspace();
  const act = useAction();
  const d = data.data;
  const items = (d?.items || []).filter((i) => (!sev || i.severity === sev) && (!kind || i.kind === kind));
  const count = (s) => (d?.groups || []).filter((g) => !s || g.severity === s).reduce((n, g) => n + g.count, 0);

  return (
    <div className="page wide">
      <div className="page-head">
        <div>
          <h1>Needs attention</h1>
          <p className="muted">
            What is waiting on a person today, most urgent first. Risk scores {d?.scoredAt ? `as of ${d.scoredAt}` : "have not been computed yet"}.
          </p>
        </div>
        <div className="actions">
          <button disabled={!can("operator","manager") || !!act.busy} onClick={() => act.run("score", () => I2C.scoreCustomers(tenant), data.reload)}>
            {act.busy === "score" ? "Scoring…" : "Re-score customers"}
          </button>
          <button className="secondary" disabled={!can("operator") || !!act.busy} onClick={() => act.run("orders", () => I2C.decideOrders(tenant), data.reload)}>
            {act.busy === "orders" ? "Checking…" : "Credit-check new orders"}
          </button>
        </div>
      </div>
      <ErrorNote error={act.error || data.error} />
      <ActionLog result={act.result} onClose={act.clear} />
      {data.loading && !d ? <Loading /> : null}

      {d && d.groups.length === 0 ? <div className="note good">Nothing needs a person right now.</div> : null}
      {d && d.groups.length > 0 ? (
        <div className="groups">
          {d.groups.map((g) => (
            <button key={g.kind} className={`group ${g.severity}${kind === g.kind ? " on" : ""}`} aria-pressed={kind === g.kind}
              onClick={() => setKind(kind === g.kind ? "" : g.kind)}>
              <span className="group-top">
                <Badge status={g.severity} />
                <span className="group-count">{g.count.toLocaleString("en-IN")}</span>
              </span>
              <span className="group-label">{g.label}</span>
              <span className="group-amount"><Amounts list={g.amounts} short empty="" /></span>
            </button>
          ))}
        </div>
      ) : null}

      {d && d.items.length > 0 ? (
        <>
          <div className="chips" role="tablist">
            {severities.map(([v, label]) => (
              <button key={v} role="tab" aria-selected={sev === v} className={sev === v ? "chip on" : "chip"} onClick={() => setSev(v)}>
                {label}
                <span className="count">{count(v).toLocaleString("en-IN")}</span>
              </button>
            ))}
            {kind ? <button className="chip on" onClick={() => setKind("")}>{d.groups.find((g) => g.kind === kind)?.label} ✕</button> : null}
          </div>
          <table>
            <thead>
              <tr><th>Severity</th><th>What to do</th><th>Why</th><th className="n">Amount</th><th className="n">Age</th><th></th></tr>
            </thead>
            <tbody>
              {items.map((i, n) => (
                <tr key={`${i.kind}-${n}`}>
                  <td><Badge status={i.severity} /></td>
                  <td>{i.title}</td>
                  <td className="muted">{i.detail}</td>
                  <td className="n">{i.currency ? <Money cents={i.amountCents} currency={i.currency} /> : ""}</td>
                  <td className="n">{i.ageDays !== null && i.ageDays !== undefined ? `${i.ageDays} d` : ""}</td>
                  <td><Link href={`/t/${tenant}/${i.link}`}>Open</Link></td>
                </tr>
              ))}
            </tbody>
          </table>
          <p className="muted small">The list shows up to 40 items per kind, largest first; the cards above count all of them.</p>
        </>
      ) : null}
    </div>
  );
}
