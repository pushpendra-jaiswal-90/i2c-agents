"use client";

import Link from "next/link";
import { useWorkspace } from "@/components/workspace";
import { I2C } from "@/lib/api";
import { Amounts, ErrorNote, Loading, useLoad } from "@/components/ui";

export default function Home() {
  const member = useWorkspace();
  const tenants = useLoad(() => I2C.tenants().then((ts) => Promise.all(ts.map((t) => I2C.summary(t.id)))), []);
  return (
    <div className="page">
      <div className="page-head">
        <div>
          <h1>Companies</h1>
          <p className="muted">Each company keeps its own customers, banks, templates and approvals.</p>
        </div>
        <div className="actions">
          <Link className="button secondary-link" href="/admin">Admin</Link>
          {member.canCreate && <Link className="button" href="/onboard">Onboard a company</Link>}
        </div>
      </div>
      <ErrorNote error={tenants.error} />
      {tenants.loading && !tenants.data ? <Loading /> : null}
      <div className="cards">
        {(tenants.data || []).map((s) => {
          const waiting = s.receipts.find((r) => r.status === "awaiting_approval")?.n || 0;
          const review = s.receipts.find((r) => r.status === "needs_review")?.n || 0;
          return (
            <Link key={s.tenant.id} href={`/t/${s.tenant.id}`} className="card">
              <div className="card-title">{s.tenant.name}</div>
              <div className="muted">
                {s.tenant.id} · {s.tenant.country} · {s.tenant.baseCurrency}
                {s.tenant.gstin ? ` · GSTIN ${s.tenant.gstin}` : ""}
              </div>
              <dl>
                <dt>Open receivables</dt>
                <dd>
                  <Amounts list={s.openReceivables} short />
                </dd>
                <dt>Open payables</dt>
                <dd>
                  <Amounts list={s.payablesOpen} short />
                </dd>
                <dt>Needs a person</dt>
                <dd>
                  {waiting} awaiting approval, {review} to review
                </dd>
                <dt>Customers</dt>
                <dd>{s.customers.toLocaleString("en-IN")}</dd>
              </dl>
            </Link>
          );
        })}
      </div>
    </div>
  );
}
