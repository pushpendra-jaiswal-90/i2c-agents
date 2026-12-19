"use client";

import { useWorkspace } from "@/components/workspace";
import Original from "@/components/original";

import { useState } from "react";
import { useParams } from "next/navigation";
import { I2C, Target } from "@/lib/api";
import { ErrorNote, Kpi, Loading, useLoad } from "@/components/ui";
import { Act, Can, Empty, Status, Tone, money, pct, words } from "@/components/target";

/** Trust controls: autonomy per module, kill switches, the period-end freeze, thresholds, changes waiting for a second
  * person, the audit chain, the evaluation gate, model routing and spend, and the shadow-run report. */
export default function Controls() {
  const { tenant } = useParams();
  const {modules=[]} = useWorkspace();
  const ar = modules.includes("ar");
  const [section,select] = useState("Automation");
  const sections = ["Automation", "Changes", ...(ar ? ["Matching rules","Shadow runs"] : []), "Models"];
  const c = useLoad(() => Target.controls(tenant), [tenant]);
  const audit = useLoad(() => Target.auditVerify(tenant).catch(() => null), [tenant]);
  const ev = useLoad(() => ar ? Target.evaluation(tenant) : Promise.resolve(null), [tenant, ar]);
  const models = useLoad(() => Target.models(tenant), [tenant]);
  const cases = useLoad(() => ar ? I2C.cases(tenant) : Promise.resolve([]), [tenant, ar]);
  const [reason, setReason] = useState("");
  const reload = () => { c.reload(); audit.reload(); };
  if (!c.data) return <div className="page"><h1>Controls</h1><ErrorNote error={c.error} />{!c.error && <Loading />}</div>;
  const p = c.data.policy;
  const pending = c.data.changes.filter((x) => x.status === "pending");
  const shadow = (cases.data || []).filter((x) => x.status === "shadow" || x.status === "suggested");
  const propose = (patch) => Target.proposePolicy(tenant, JSON.stringify(patch), reason || "changed in the console");

  return (
    <div className="page wide module-home">
      <div className="page-head">
        <div>
          <h1>Controls</h1>
          <p className="muted">What the agents may do on their own. Tightening applies at once; loosening waits for a second person.
            Policy version {c.data.version}.</p>
        </div>
      </div>
      <div className="kpis">
        <Kpi label="Audit chain" hint={audit.data ? `${audit.data.checked} entries checked` : ""}>
          {audit.data ? <Status value={audit.data.intact ? "intact" : "failed"} /> : "-"}
        </Kpi>
        <Kpi label="Period freeze" hint={p.period_freeze.active ? p.period_freeze.reason : "postings allowed"}>
          {p.period_freeze.active ? <Tone tone="bad">frozen{p.period_freeze.until ? ` to ${p.period_freeze.until}` : ""}</Tone> : <Tone tone="good">open</Tone>}
        </Kpi>
        <Kpi label="Changes waiting">{pending.length}</Kpi>
        <Kpi label="Legal hold">{p.legal_hold ? <Tone tone="bad">on</Tone> : "off"}</Kpi>
      </div>

      <section className="desk" aria-label="Control settings">
      <div className="desk-head"><div>
        {sections.map(s=><button key={s} aria-pressed={section===s} onClick={()=>select(s)}>
          {s}{s==="Changes" && pending.length ? " ("+pending.length+")" : ""}
        </button>)}
      </div></div>
      {section==="Automation" && <>
      <Can perm="policy.propose">
        <label className="row">Reason for changes <input value={reason} onChange={(e) => setReason(e.target.value)} placeholder="Why (kept in the audit trail)" /></label>
      </Can>

      <h2>Autonomy and kill switches</h2>
      <table>
        <thead><tr><th>Module</th><th>Autonomy</th><th>Kill switch</th><th></th></tr></thead>
        <tbody>
          {Object.keys(p.kill_switches).map((m) => (
            <tr key={m}>
              <td>{words(m)}</td>
              <td>
                {p.autonomy[m] || (m === "invoice_quality" ? p.autonomy.invoice_release : "-")}
                <Can perm="policy.propose">
                  {p.autonomy[m] !== undefined && (
                    <select aria-label={`autonomy for ${words(m)}`} value={p.autonomy[m]} onChange={async (e) => {
                      try { await propose({ autonomy: { [m]: e.target.value } }); } catch (err) { alert(err.message); }
                      reload();
                    }}>
                      {c.data.ladder.map((r) => <option key={r} value={r}>{words(r)}</option>)}
                    </select>
                  )}
                </Can>
              </td>
              <td>{p.kill_switches[m] ? <Tone tone="bad">stopped</Tone> : <Tone tone="good">running</Tone>}</td>
              <td>
                <Can perm="policy.propose">
                  <Act label={p.kill_switches[m] ? "Restart (needs a second person)" : "Stop now"}
                    confirm={p.kill_switches[m] ? undefined : `Stop ${words(m)}? Agents stop acting at once.`}
                    run={() => Target.killSwitch(tenant, m, !p.kill_switches[m], reason || "kill switch in the console")} after={reload} />
                </Can>
              </td>
            </tr>
          ))}
        </tbody>
      </table>

      <h2>Period-end freeze</h2>
      <Can perm="policy.propose" otherwise={<p className="muted">{p.period_freeze.active ? "Frozen." : "Not frozen."}</p>}>
        <FreezeForm tenant={tenant} freeze={p.period_freeze} after={reload} />
      </Can>

      </>}
      {section==="Matching rules" && <>
      <h2>Thresholds</h2>
      <table>
        <thead><tr><th>Exception type</th><th className="n">Confidence to post</th></tr></thead>
        <tbody>{Object.entries(p.thresholds).map(([k, v]) => <tr key={k}><td>{words(k)}</td><td className="n">{pct(v, 0)}</td></tr>)}</tbody>
      </table>
      <p className="muted">Held for a named approver above: {Object.entries(p.materiality).map(([k, v]) => `${k} ${money(v, k === "default" ? "USD" : k)}`).join(" · ")}.
        Audit sample {p.audit_sample_bps / 100}% of eligible candidates.</p>

      </>}
      {section==="Changes" && <>
      <h2>Changes</h2>
      {c.data.changes.length === 0 ? <Empty>No policy changes yet.</Empty> : (
        <table>
          <thead><tr><th>When</th><th>Change</th><th>Reason</th><th>By</th><th>Status</th><th></th></tr></thead>
          <tbody>
            {c.data.changes.map((x) => (
              <tr key={x.id}>
                <td>{x.proposedAt}</td>
                <td><code>{x.kind} {x.subject} {JSON.stringify(x.payload).slice(0, 120)}</code></td>
                <td>{x.reason}</td>
                <td>{x.proposedBy}</td>
                <td><Status value={x.status} />{x.decidedBy && <span className="muted"> {x.decidedBy}</span>}{x.ownerException && <Tone tone="warn">owner exception</Tone>}</td>
                <td>{x.status === "pending" && <Can perm="policy.approve">
                  <Act label="Approve" kind="primary" run={() => Target.decideChange(tenant, x.id, "approve")} after={reload} />
                  <Act label="Reject" run={() => Target.decideChange(tenant, x.id, "reject")} after={reload} />
                </Can>}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}

      </>}
      {section==="Shadow runs" && <>
      <h2>Shadow and suggested runs</h2>
      <ErrorNote error={cases.error || ev.error} />
      <p className="muted">These proposals have not changed invoice balances.</p>
      {cases.loading ? <Loading/> : cases.error ? null : shadow.length === 0 ? <Empty>None.</Empty> : (
        <table>
          <thead><tr><th>Payment</th><th>Customer</th><th className="n">Amount</th><th>Exception</th><th className="n">Confidence</th><th>Decision</th></tr></thead>
          <tbody>{shadow.slice(0, 50).map((x) => (
            <tr key={x.caseId}><td>{x.paymentRef} · <Original kind="receipts" id={x.paymentRef} /></td><td>{x.customerId || "-"}</td><td className="n">{money(x.amountCents, x.currency)}</td>
              <td>{I2C.exceptionLabel(x.exceptionType)}</td><td className="n">{pct(x.confidence, 0)}</td><td>{x.status === "shadow" ? "Shadow only" : "suggested"}</td></tr>
          ))}</tbody>
        </table>
      )}

      <h2>Evaluation gate</h2>
      {ev.data && <EvalPanel tenant={tenant} ev={ev.data} after={ev.reload} />}

      </>}
      {section==="Models" && <>
      <h2>Models</h2>
      <ErrorNote error={models.error}/>
      {models.data && (
        <>
          <p className="muted">Spend this month {models.data.used.toLocaleString()} of {models.data.budget.toLocaleString()} tokens. Personal data is
            {models.data.redact ? " redacted" : " NOT redacted"} before any call. Breakers: {Object.entries(models.data.breakers).map(([k, v]) => `${k} ${v}`).join(", ")}.
            {!models.data.anthropicConfigured && " No model credentials: answers come from templates and rules."}</p>
          <table>
            <thead><tr><th>Task</th><th>Route</th><th>Provider used</th><th className="n">Calls</th><th className="n">Tokens in / out</th><th className="n">Fell back</th></tr></thead>
            <tbody>{models.data.byTask.map((r) => (
              <tr key={r.task + r.provider}><td>{words(r.task)}</td><td>{models.data.routes[r.task]}</td><td>{r.provider}</td><td className="n">{r.calls}</td>
                <td className="n">{r.inputTokens} / {r.outputTokens}</td><td className="n">{r.notOk}</td></tr>
            ))}</tbody>
          </table>
        </>
      )}
      </>}
      </section>
    </div>
  );
}

function FreezeForm({ tenant, freeze, after }) {
  const [until, setUntil] = useState(freeze.until || "");
  const [why, setWhy] = useState(freeze.reason || "");
  return (
    <div className="row">
      <label>Until <input type="date" value={until} onChange={(e) => setUntil(e.target.value)} /></label>
      <label>Reason <input value={why} onChange={(e) => setWhy(e.target.value)} placeholder="Month-end close" /></label>
      {freeze.active
        ? <Act label="Lift the freeze (needs a second person)" run={() => Target.freeze(tenant, false, undefined, why || "freeze lifted")} after={after} />
        : <Act label="Freeze postings" kind="primary" confirm="Stop all postings until the date?" run={() => Target.freeze(tenant, true, until || undefined, why || "period-end close")} after={after} />}
    </div>
  );
}

function EvalPanel({ tenant, ev, after }) {
  const last = ev.reports[0];
  const th = ev.thresholds;
  return (
    <>
      <p className="muted">Autonomy for cash application can be raised only on a report that passes: precision at least {pct(th.precision)}, the
        Wilson lower bound at least {pct(th.lowerBound)} on {th.sample}+ eligible candidates, automation at least {pct(th.automation, 0)},
        and every injected remittance left unposted.</p>
      {last ? (
        <div className="kpis">
          <Kpi label="Last report" hint={last.at}><Status value={last.passed ? "approved" : "held"} /></Kpi>
          <Kpi label="Precision">{pct(last.result.precision)}</Kpi>
          <Kpi label="Lower bound" hint={`${last.result.automatic} eligible candidates`}>{pct(last.result.lower_bound)}</Kpi>
          <Kpi label="Automation">{pct(last.result.automation)}</Kpi>
          <Kpi label="Injection">{last.result.injection_cases>0 && last.result.injection_safe===last.result.injection_cases ? "safe" : "UNSAFE"}</Kpi>
        </div>
      ) : <Empty>No shadow evaluation yet.</Empty>}
      {last && <table>
        <thead><tr><th>Source</th><th>Exception</th><th>Correct / candidates</th><th>Receipts</th><th>Gate</th></tr></thead>
        <tbody>{ev.reports.map(r=><tr key={r.id}><td>{r.result.source || "—"}</td><td>{r.result.exception || "—"}</td>
          <td>{r.result.correct} / {r.result.automatic}</td><td>{r.result.receipts}</td>
          <td>{r.passed?"Passed":r.result.sample_sufficient?"Held":"Insufficient sample"}</td></tr>)}</tbody>
      </table>}
      <Can perm="evaluation.run">
        <Act label="Run the injection cases now" run={async () => {
          const r = await Target.runEvaluation(tenant);
          return { result: `${r.injectionCases} case(s): ${r.injectionSafe ? "nothing was posted" : "UNSAFE"}` };
        }} after={after} />
      </Can>
    </>
  );
}
