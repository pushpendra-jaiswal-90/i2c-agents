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
export default function Attention({ap=false, compact=false}) {
  const { tenant } = useParams();
  const data = useLoad(() => I2C.attention(tenant), [tenant]);
  const [sev, setSev] = useState("");
  const [kind, setKind] = useState("");
  const { can } = useWorkspace();
  const act = useAction();
  const raw = data.data;
  const belongs = row => (row.link==="payables")===ap;
  const d = raw && {...raw,groups:raw.groups.filter(belongs),items:raw.items.filter(belongs)};
  const items = (d?.items || []).filter((i) => (!sev || i.severity === sev) && (!kind || i.kind === kind));
  const count = (s) => (d?.groups || []).filter((g) => !s || g.severity === s).reduce((n, g) => n + g.count, 0);

  return (
    <div className={compact ? "priority-list" : "page wide"}>
      {!compact && <div className="page-head">
        <div>
          <h1>{ap?"AP":"AR"} · Needs attention</h1>
          <p className="muted">
            {ap?"Payment runs, supplier checks and tax deadlines.":"Receipts, orders and customer risks."}
          </p>
        </div>
        {!ap && <div className="actions">
          <button disabled={!can("operator","manager") || !!act.busy} onClick={() => act.run("score", () => I2C.scoreCustomers(tenant), data.reload)}>
            {act.busy === "score" ? "Scoring…" : "Re-score customers"}
          </button>
          <button className="secondary" disabled={!can("operator") || !!act.busy} onClick={() => act.run("orders", () => I2C.decideOrders(tenant), data.reload)}>
            {act.busy === "orders" ? "Checking…" : "Credit-check new orders"}
          </button>
        </div>}
      </div>}
      <ErrorNote error={act.error || data.error} />
      <ActionLog result={act.result} onClose={act.clear} />
      {data.loading && !d ? <Loading /> : null}

      {d && d.groups.length === 0 ? <div className="note good">Nothing needs a person right now.</div> : null}
      {!compact && d && d.groups.length > 0 ? (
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
                <span className="count">{compact ? d.items.filter(i=>!v || i.severity===v).length : count(v).toLocaleString("en-IN")}</span>
              </button>
            ))}
            {kind ? <button className="chip on" onClick={() => setKind("")}>{d.groups.find((g) => g.kind === kind)?.label} ✕</button> : null}
          </div>
          <table>
            <thead>
              <tr><th>Severity</th><th>What to do</th><th>Why</th><th className="n">Amount</th><th className="n">Age</th><th></th></tr>
            </thead>
            <tbody>
              {(compact ? items.slice(0,8) : items).map((i, n) => (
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
          {compact && items.length>8 && <p className="muted small">Showing 8 of {items.length} priority rows</p>}
          {!items.length && <p className="muted">No items at this priority.</p>}
          {!compact && <p className="muted small">Up to 40 items per category, largest first. The cards count all items.</p>}
        </>
      ) : null}
    </div>
  );
}
