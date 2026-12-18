"use client";

import Link from "next/link";
import { I2C } from "@/lib/api";
import { Amounts, ErrorNote, Kpi, Loading, useLoad } from "@/components/ui";

export default function AdminOverview() {
  const health = useLoad(() => I2C.adminHealth(), []);
  const tenants = useLoad(() => I2C.adminTenants(), []);
  const h = health.data;
  const down = h ? h.services.filter((s) => !s.up) : [];
  const ts = tenants.data || [];
  const sum = (f) => ts.reduce((a, t) => a + f(t), 0);
  const receipts = (t, s) => t.receipts.find((r) => r.status === s)?.n || 0;

  return (
    <div className="page wide">
      <div className="page-head">
        <div>
          <h1>Admin overview</h1>
          <p className="muted">Service health and every tenant at a glance. Times are the database clock (UTC).</p>
        </div>
        <div className="actions">
          <button className="secondary" onClick={() => { health.reload(); tenants.reload(); }}>Refresh</button>
          <Link className="button" href="/onboard">Onboard a company</Link>
        </div>
      </div>

      <ErrorNote error={health.error || tenants.error} />
      {ts.length > 0 ? (
        <div className="kpis">
          <Kpi label="Tenants">{ts.length}</Kpi>
          <Kpi label="Customers">{sum((t) => t.customers).toLocaleString("en-IN")}</Kpi>
          <Kpi label="Receipts awaiting approval">{sum((t) => receipts(t, "awaiting_approval"))}</Kpi>
          <Kpi label="Receipts to review">{sum((t) => receipts(t, "needs_review"))}</Kpi>
          <Kpi label="Orders waiting on credit">{sum((t) => t.ordersWaiting)}</Kpi>
          <Kpi label="Services down">{h ? down.length : "-"}</Kpi>
        </div>
      ) : null}

      <h2>Services</h2>
      {health.loading && !h ? <Loading what="Checking services" /> : null}
      {h ? (
        <>
          {down.length > 0 ? <div className="note bad" role="alert">{down.map((s) => s.name).join(", ")} not answering.</div> : null}
          <table className="compact">
            <thead><tr><th>Service</th><th>State</th><th>Detail</th><th>Address</th><th className="n">Response</th></tr></thead>
            <tbody>
              {h.services.map((s) => (
                <tr key={s.name}>
                  <td><strong>{s.name}</strong></td>
                  <td><span className={`badge ${s.up ? "good" : "bad"}`}>{s.up ? "Up" : "Down"}</span></td>
                  <td className="muted small">{s.detail}</td>
                  <td className="muted small mono">{s.url}</td>
                  <td className="n">{s.up ? `${s.latencyMs} ms` : ""}</td>
                </tr>
              ))}
            </tbody>
          </table>
          <p className="muted small">Checked {h.checkedAt}. MCP servers count as up when they answer HTTP at all (a plain GET gets 405 or 406).</p>
        </>
      ) : null}

      <h2>Tenants</h2>
      {tenants.loading && !tenants.data ? <Loading /> : null}
      {ts.length > 0 ? (
        <table>
          <thead>
            <tr>
              <th>Company</th><th className="n">Customers</th><th className="n">Invoices</th><th className="n">Open receivables</th>
              <th>Receipts</th><th className="n">Critical / high</th><th className="n">Orders waiting</th><th className="n">Banks</th><th>Scored</th><th>Last agent run</th>
            </tr>
          </thead>
          <tbody>
            {ts.map((t) => (
              <tr key={t.tenant.id}>
                <td>
                  <Link href={`/t/${t.tenant.id}`}>{t.tenant.name}</Link>
                  <div className="muted small">{t.tenant.id} · {t.tenant.country} · {t.tenant.baseCurrency}</div>
                </td>
                <td className="n">{t.customers.toLocaleString("en-IN")}</td>
                <td className="n">{t.invoices.toLocaleString("en-IN")}</td>
                <td className="n"><Amounts list={t.openReceivables} short /></td>
                <td className="small">
                  {receipts(t, "posted")} posted
                  {receipts(t, "awaiting_approval") ? <>, <Link href={`/t/${t.tenant.id}/receipts`}>{receipts(t, "awaiting_approval")} awaiting approval</Link></> : null}
                  {receipts(t, "needs_review") ? <>, {receipts(t, "needs_review")} to review</> : null}
                </td>
                <td className="n"><Link href={`/t/${t.tenant.id}/attention`}>{t.critical} / {t.high}</Link></td>
                <td className="n">{t.ordersWaiting ? <Link href={`/t/${t.tenant.id}/orders`}>{t.ordersWaiting}</Link> : 0}</td>
                <td className="n">{t.bankAccounts}</td>
                <td className="muted small nowrap">{t.scoredAt || "never"}</td>
                <td className="small">
                  {t.lastActivity ? <Link href={`/admin/trace?tenant=${encodeURIComponent(t.tenant.id)}`}>{t.lastActivity}</Link> : <span className="muted">none</span>}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      ) : null}
    </div>
  );
}
