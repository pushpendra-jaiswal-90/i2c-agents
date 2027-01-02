"use client";

import { useState } from "react";
import { useParams } from "next/navigation";
import { Target } from "@/lib/api";
import { ErrorNote, Loading, useLoad } from "@/components/ui";
import { Act, Can, Empty, Status, words } from "@/components/target";

/** Connections out of and into the platform: bank SFTP and API feeds, the SAP journal, WhatsApp and email, the credit
  * bureau, outbound webhooks and the secrets they use. Credentials never go in a connector's settings: they live in the
  * encrypted secrets store and the settings name them (for example password_secret: "hdfc.sftp"). */
const examples = {
  bank_sftp: { host: "sftp.bank.example", user: "acme", host_key_sha256: "SHA256:…", password_secret: "bank.sftp.password", remote_statements_dir: "outgoing", remote_upload_dir: "incoming", pattern: ".*\\.(xml|sta|csv)$" },
  bank_api: { base_url: "https://api.bank.example/v1", token_url: "https://api.bank.example/oauth/token", client_id: "acme", client_secret_secret: "bank.api.client", transactions_path: "transactions", items_field: "transactions" },
  sap_journal: { url: "https://sap.example/sap/bc/srt/scs_ext/sap/journalentrycreaterequestconfi", username: "I2C_COMM", password_secret: "sap.password", company_code: "1000", document_type: "DZ" },
  whatsapp: { phone_number_id: "1234567890", token_secret: "whatsapp.token", language: "en" },
  email: { from: "accounts@yourcompany.example", api_key_secret: "resend.key", subject: "Payment reminder" },
  credit_bureau: { bureau: "crif" },
  // TallyPrime: live mode posts XML to Tally's HTTP server (F1 Help > Settings > Connectivity: "Client/Server", port 9000)
  // export_from (yyyy-mm-dd): the first day whose receipts and payments go into the books; required before vouchers are sent.
  // company: required in live mode, exactly as Tally shows it
  tally: { url: "http://tally-pc:9000", company: "Acme Industries Pvt Ltd", export_from: "", debtor_groups: ["Sundry Debtors"], creditor_groups: ["Sundry Creditors"],
    ledgers: { bank: "HDFC Bank", tds_receivable: "TDS Receivable", tds_payable: "TDS Payable", deductions: "Discount Allowed", bank_charges: "Bank Charges" },
    party_map: {}, every_minutes: 60 },
  // MCSCA (Mehta Computer Services, Surat): live mode reads its MySQL database with a read-only account
  mcs: { host: "mcs-server", port: "3306", database: "mcsca", user: "i2c_readonly", password_secret: "mcs.db.password", company: "01", year: "2026",
    export_from: "", sales_books: ["SALE"], purchase_books: ["PURC"], debtor_groups: ["SD"], creditor_groups: ["SC"], receipt_book: "BANK", payment_book: "BANK", journal_book: "JRNL",
    account_codes: { "HDFC Bank": "B0001" }, party_map: {}, every_minutes: 60 },
};

export default function Integrations() {
  const { tenant } = useParams();
  const i = useLoad(() => Target.integrations(tenant), [tenant]);
  const c = useLoad(() => Target.connectors(tenant), [tenant]);
  const s = useLoad(() => Target.secrets(tenant), [tenant]);
  const [hook, setHook] = useState({ url: "", types: "" });
  const [shown, setShown] = useState(null);
  const [conn, setConn] = useState({ id: "", kind: "bank_sftp", mode: "sandbox", config: JSON.stringify(examples.bank_sftp, null, 2) });
  const [sec, setSec] = useState({ name: "", value: "" });
  const [journal, setJournal] = useState(null);
  const [day, setDay] = useState(new Date().toISOString().slice(0, 10));
  const d = i.data || {};
  const reloadAll = () => { i.reload(); c.reload(); s.reload(); };
  return (
    <div className="page">
      <div className="page-head"><div>
        <h1>Integrations</h1>
        <p className="muted">Sandbox connectors write to local folders so you can try everything without a bank or SAP account.
          Switch a connector to live once its credentials are in the secrets store.</p>
      </div></div>
      <ErrorNote error={i.error || c.error || s.error} />

      <section className="panel">
        <h2>Connectors</h2>
        {!c.data ? <Loading /> : c.data.length === 0 ? <Empty>No connectors yet.</Empty> : (
          <table>
            <thead><tr><th>Id</th><th>Kind</th><th>Mode</th><th>Last run</th><th>Result</th><th className="n">Failures</th><th /></tr></thead>
            <tbody>{c.data.map((x) => (
              <tr key={x.id}>
                <td>{x.id}</td><td>{words(x.kind)}</td><td><Status value={x.mode} /></td><td>{x.lastRun || "-"}</td>
                <td className="muted">{typeof x.lastResult === "string" ? x.lastResult : x.lastResult ? JSON.stringify(x.lastResult) : "-"}</td>
                <td className="n">{x.failures > 0 ? <span className="badge bad">{x.failures}</span> : 0}</td>
                <td><Can perm="platform.admin"><div className="row">
                  {x.enabled && <Act label="Run now" run={() => Target.runConnector(tenant, x.id)} after={c.reload} />}
                  <Act label={x.enabled ? "Switch off" : "Switch on"} run={() => Target.setConnector(tenant, x.id, !x.enabled)} after={c.reload} />
                  <button className="secondary" onClick={() => setConn({ id: x.id, kind: x.kind, mode: x.mode, config: JSON.stringify(x.config, null, 2) })}>Edit</button>
                </div></Can></td>
              </tr>))}</tbody>
          </table>
        )}
        <Can perm="platform.admin">
          <h3>Add or change a connector</h3>
          <div className="row">
            <label>Id <input value={conn.id} onChange={(e) => setConn({ ...conn, id: e.target.value })} placeholder="hdfc-sftp" /></label>
            <label>Kind <select value={conn.kind} onChange={(e) => setConn({ ...conn, kind: e.target.value, config: JSON.stringify(examples[e.target.value], null, 2) })}>
              {Object.keys(examples).map((k) => <option key={k} value={k}>{words(k)}</option>)}</select></label>
            <label>Mode <select value={conn.mode} onChange={(e) => setConn({ ...conn, mode: e.target.value })}>
              <option value="sandbox">sandbox</option><option value="live">live</option></select></label>
          </div>
          <textarea rows={8} className="mono" aria-label="Settings (JSON)" value={conn.config} onChange={(e) => setConn({ ...conn, config: e.target.value })} />
          <Act label="Save connector" kind="primary" disabled={!conn.id}
            run={() => { JSON.parse(conn.config); return Target.putConnector(tenant, conn.id.trim(), conn.kind, conn.mode, conn.config); }} after={c.reload} />
        </Can>
      </section>

      <section className="panel">
        <h2>Secrets</h2>
        <p className="muted">Encrypted with AES-256-GCM. Values are never shown again after saving; every read is in the audit log.</p>
        {!s.data ? <Loading /> : s.data.length === 0 ? <Empty>No secrets stored.</Empty> : (
          <table>
            <thead><tr><th>Name</th><th>Key version</th><th>Created</th><th>Rotated</th><th>Last read</th><th /></tr></thead>
            <tbody>{s.data.map((x) => (
              <tr key={x.tenant + x.name}><td>{x.name}{x.tenant === "*" && <span className="muted"> (platform)</span>}</td><td>{x.keyVersion}</td>
                <td>{x.createdAt} <span className="muted">{x.createdBy}</span></td><td>{x.rotatedAt || "-"}</td><td>{x.lastReadAt || "-"}</td>
                <td>{x.tenant !== "*" && <Can perm="platform.admin"><Act label="Delete" confirm={`Delete secret ${x.name}? Connectors that use it will stop.`}
                  run={() => Target.deleteSecret(tenant, x.name)} after={s.reload} /></Can>}</td></tr>))}</tbody>
          </table>
        )}
        <Can perm="platform.admin">
          <div className="row">
            <label>Name <input value={sec.name} onChange={(e) => setSec({ ...sec, name: e.target.value })} placeholder="bank.sftp.password" /></label>
            <label>Value <input type="password" autoComplete="new-password" value={sec.value} onChange={(e) => setSec({ ...sec, value: e.target.value })} /></label>
            <Act label="Save secret" kind="primary" disabled={!sec.name || !sec.value}
              run={() => Target.putSecret(tenant, sec.name.trim(), sec.value)} after={() => { setSec({ name: "", value: "" }); s.reload(); }} />
          </div>
        </Can>
      </section>

      <section className="panel">
        <h2>Webhooks</h2>
        {shown && <p className="note warn" role="status">Signing secret, shown once: <code>{shown}</code></p>}
        {!i.data ? <Loading /> : (d.webhooks || []).length === 0 ? <Empty>No webhooks.</Empty> : (
          <table>
            <thead><tr><th>URL</th><th>Events</th><th>Created</th><th>State</th><th /></tr></thead>
            <tbody>{d.webhooks.map((x) => (
              <tr key={x.id}><td>{x.url}</td><td>{x.types.join(", ") || "all"}</td><td>{x.createdAt} <span className="muted">{x.createdBy}</span></td>
                <td>{x.active ? <span className="badge good">on</span> : <span className="badge neutral">off</span>}</td>
                <td><Can perm="platform.admin"><Act label={x.active ? "Switch off" : "Switch on"} run={() => Target.setWebhook(tenant, x.id, !x.active)} after={i.reload} /></Can></td></tr>))}</tbody>
          </table>
        )}
        <Can perm="platform.admin">
          <div className="row">
            <label>URL <input type="url" value={hook.url} onChange={(e) => setHook({ ...hook, url: e.target.value })} placeholder="https://…" /></label>
            <label>Event types <input value={hook.types} onChange={(e) => setHook({ ...hook, types: e.target.value })} placeholder="payment.applied, invoice.released (blank = all)" /></label>
            <Act label="Add webhook" kind="primary" disabled={!hook.url}
              run={() => Target.addWebhook(tenant, hook.url.trim(), hook.types.split(",").map((x) => x.trim()).filter(Boolean))}
              after={(r) => { setShown(r && r.secret); setHook({ url: "", types: "" }); i.reload(); }} />
          </div>
        </Can>
        {(d.deliveries || []).length > 0 && <>
          <h3>Deliveries</h3>
          <table>
            <thead><tr><th>Event</th><th>Type</th><th>Status</th><th className="n">Attempts</th><th>Last answer</th><th /></tr></thead>
            <tbody>{d.deliveries.map((x) => (
              <tr key={`${x.eventId}-${x.subscriptionId}`}><td>{x.eventId}</td><td>{x.type}</td><td><Status value={x.status} /></td><td className="n">{x.attempts}</td>
                <td className="muted">{x.lastStatus || ""} {x.lastError}</td>
                <td>{x.status !== "delivered" && <Can perm="platform.admin"><Act label="Replay" run={() => Target.replayDelivery(tenant, x.eventId, x.subscriptionId)} after={i.reload} /></Can>}</td></tr>))}</tbody>
          </table>
        </>}
        {(d.events || []).length > 0 && <details><summary>Latest events ({d.events.length})</summary>
          <table><tbody>{d.events.map((e) => <tr key={e.id}><td>{e.id}</td><td>{e.type}</td><td>{e.subject}</td></tr>)}</tbody></table></details>}
      </section>

      <section className="panel">
        <h2>SAP journal</h2>
        <p className="muted">Builds the day's cash postings as a balanced journal. A dry run shows it without recording; posting needs approval rights.</p>
        <div className="row">
          <label>Day <input type="date" value={day} onChange={(e) => setDay(e.target.value)} /></label>
          <Act label="Dry run" run={() => Target.journal(tenant, day, true)} after={(r) => setJournal(r)} />
          <Can perm="cash.approve"><Act label="Record journal" kind="primary" confirm="Record this day's journal? It can be posted to SAP once." run={() => Target.journal(tenant, day, false)} after={(r) => { setJournal(r); reloadAll(); }} /></Can>
        </div>
        {journal && <pre className="letter">{journal.csv || JSON.stringify(journal, null, 2)}</pre>}
      </section>
      {(d.migrations || []).length > 0 && <details><summary>Database migrations ({d.migrations.length})</summary>
        <ul className="muted">{d.migrations.map((m) => <li key={m.id}>{m.id} · {m.at}</li>)}</ul></details>}
    </div>
  );
}
