"use client";

import Link from "next/link";
import { Suspense, useEffect, useState } from "react";
import { useParams, useRouter, useSearchParams } from "next/navigation";
import { useWorkspace } from "@/components/workspace";
import { I2C } from "@/lib/api";
import { ActionLog, Amounts, Band, ErrorNote, Kpi, Loading, Money, useAction, useLoad } from "@/components/ui";

const sorts = [
  ["churn", "Revenue at risk"],
  ["credit", "Credit risk"],
  ["revenue", "Revenue"],
  ["exposure", "Exposure"],
  ["name", "Name"],
];
const pageSize = 50;

export default function Page() {
  return (
    <Suspense fallback={<div className="page"><Loading /></div>}>
      <Customers />
    </Suspense>
  );
}

function Customers() {
  const { tenant } = useParams();
  const router = useRouter();
  const sp = useSearchParams();
  const query = {
    sort: sp.get("sort") || "churn",
    churn: sp.get("churn") || "",
    credit: sp.get("credit") || "",
    q: sp.get("q") || "",
    offset: Number(sp.get("offset") || 0),
  };
  const key = JSON.stringify(query);
  const page = useLoad(() => I2C.customers(tenant, { ...query, limit: pageSize }), [tenant, key]);
  const [search, setSearch] = useState(query.q);
  useEffect(() => setSearch(query.q), [query.q]);
  const { can } = useWorkspace();
  const act = useAction();
  const set = (changes) => {
    const next = { ...query, offset: 0, ...changes };
    const qs = Object.entries(next).filter(([k, v]) => v && !(k === "sort" && v === "churn")).map(([k, v]) => `${k}=${encodeURIComponent(v)}`).join("&");
    router.replace(qs ? `?${qs}` : "?", { scroll: false });
  };
  const d = page.data;
  const band = (list, b) => list?.find((x) => x.status === b)?.n || 0;

  return (
    <div className="page wide">
      <div className="page-head">
        <div>
          <h1>Customers</h1>
          <p className="muted">
            Churn risk (is the customer drifting away?) and credit risk (will the next invoices be paid?), with the reasons and what to do.
            {d?.scoredAt ? ` Scored ${d.scoredAt}.` : " Not scored yet."}
          </p>
        </div>
        <div className="actions">
          <button disabled={!can("operator","manager") || !!act.busy} onClick={() => act.run("score", () => I2C.scoreCustomers(tenant), page.reload)}>
            {act.busy === "score" ? "Scoring…" : "Score customers"}
          </button>
        </div>
      </div>
      <ErrorNote error={act.error || page.error} />
      <ActionLog result={act.result} onClose={act.clear} />

      {d ? (
        <div className="kpis">
          <Kpi label="Customers">{d.total.toLocaleString("en-IN")}</Kpi>
          <Kpi label="High churn risk" hint="12-month revenue of these customers">
            {band(d.churnBands, "high")} · <Amounts list={d.revenueAtRisk} short empty="-" />
          </Kpi>
          <Kpi label="Medium churn risk">{band(d.churnBands, "medium")}</Kpi>
          <Kpi label="High credit risk">{band(d.creditBands, "high")}</Kpi>
          <Kpi label="Medium credit risk">{band(d.creditBands, "medium")}</Kpi>
        </div>
      ) : null}

      <form className="row filters" onSubmit={(e) => { e.preventDefault(); set({ q: search.trim() }); }}>
        <label>Search
          <input value={search} onChange={(e) => setSearch(e.target.value)} placeholder="Name, id or city" />
        </label>
        <label>Churn risk
          <select value={query.churn} onChange={(e) => set({ churn: e.target.value })}>
            <option value="">Any</option><option value="high">High</option><option value="medium">Medium</option><option value="low">Low</option>
          </select>
        </label>
        <label>Credit risk
          <select value={query.credit} onChange={(e) => set({ credit: e.target.value })}>
            <option value="">Any</option><option value="high">High</option><option value="medium">Medium</option><option value="low">Low</option>
          </select>
        </label>
        <label>Sort by
          <select value={query.sort} onChange={(e) => set({ sort: e.target.value })}>
            {sorts.map(([v, l]) => <option key={v} value={v}>{l}</option>)}
          </select>
        </label>
        <button type="submit" className="secondary">Search</button>
      </form>

      {page.loading && !d ? <Loading /> : null}
      {d && d.rows.length === 0 ? <p className="muted">No customers match.</p> : null}
      {d && d.rows.length > 0 ? (
        <>
          <table>
            <thead>
              <tr>
                <th>Customer</th><th>Segment</th><th>Churn</th><th>Credit</th><th className="n">12-month revenue</th>
                <th className="n">Exposure / limit</th><th>Main reason</th><th className="n">Orders waiting</th>
              </tr>
            </thead>
            <tbody>
              {d.rows.map((c) => (
                <tr key={c.customerId} className="clickable" tabIndex={0}
                  onClick={() => router.push(`/t/${tenant}/customers/${encodeURIComponent(c.customerId)}`)}
                  onKeyDown={(e) => e.key === "Enter" && router.push(`/t/${tenant}/customers/${encodeURIComponent(c.customerId)}`)}>
                  <td>
                    <Link href={`/t/${tenant}/customers/${encodeURIComponent(c.customerId)}`} onClick={(e) => e.stopPropagation()}>{c.name}</Link>
                    <div className="muted small">{c.customerId}{c.city ? ` · ${c.city}` : ""}</div>
                  </td>
                  <td className="muted">{c.segment ? c.segment.replace("_", " ") : ""}</td>
                  <td><Band band={c.churnBand} score={c.churnScore} /></td>
                  <td><Band band={c.creditBand} score={c.creditScore} /></td>
                  <td className="n"><Money cents={c.revenue12mCents} currency={c.currency} short /></td>
                  <td className="n">
                    <Money cents={c.exposureCents} currency={c.currency} short />
                    {c.creditLimitCents ? <span className="muted"> / {I2C.shortMoney(c.creditLimitCents, c.currency)}</span> : null}
                  </td>
                  <td className="muted small">{c.topSignal || ""}</td>
                  <td className="n">{c.pendingOrders || ""}</td>
                </tr>
              ))}
            </tbody>
          </table>
          <div className="row pager">
            <button className="secondary" disabled={query.offset === 0} onClick={() => set({ offset: Math.max(0, query.offset - pageSize) })}>Previous</button>
            <span className="muted">
              {query.offset + 1}–{Math.min(query.offset + pageSize, d.total)} of {d.total.toLocaleString("en-IN")}
            </span>
            <button className="secondary" disabled={query.offset + pageSize >= d.total} onClick={() => set({ offset: query.offset + pageSize })}>Next</button>
          </div>
        </>
      ) : null}
    </div>
  );
}
