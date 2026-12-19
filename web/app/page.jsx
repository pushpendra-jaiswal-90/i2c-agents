"use client";

import { Offers } from "@/components/subscriptions";
import Link from "next/link";
import { useWorkspace } from "@/components/workspace";
import { I2C } from "@/lib/api";
import { Amounts, ErrorNote, Loading, useLoad } from "@/components/ui";

export default function Home() {
  const member = useWorkspace();
  const {modules=[]}=member;
  const ar=modules.includes("ar");
  const ap=modules.includes("ap") && !["partner","accounts_executive"].includes(member.role);
  const tenants = useLoad(() => !ar && !ap ? Promise.resolve([]) : I2C.tenants().then((ts) => Promise.all(ts.map((t) => I2C.summary(t.id)))), [ar,ap]);
  return (
    <div className="page">
      <div className="page-head">
        <div>
          <h1>Companies</h1>
          <p className="muted">Each company keeps its own customers, banks, templates and approvals.</p>
        </div>
        <div className="actions">
          <Link className="button secondary-link" href="/admin">Admin</Link>
          {(ar || ap) && member.canCreate && <Link className="button" href="/onboard">Onboard a company</Link>}
        </div>
      </div>
      {!ar && !ap && <h2>Choose a paid module to start</h2>}
      <Offers/>
      <ErrorNote error={tenants.error} />
      {tenants.loading && !tenants.data ? <Loading /> : null}
      <div className="cards">
        {(tenants.data || []).map((s) => {
          const waiting = s.receipts.find((r) => r.status === "awaiting_approval")?.n || 0;
          const review = s.receipts.find((r) => r.status === "needs_review")?.n || 0;
          return (
            <section key={s.tenant.id} className="card">
              <div className="card-title">{s.tenant.name}</div>
              <div className="muted">
                {s.tenant.id} · {s.tenant.country} · {s.tenant.baseCurrency}
                {s.tenant.gstin ? ` · GSTIN ${s.tenant.gstin}` : ""}
              </div>
              <dl>
                {ar && <><dt>Open receivables</dt>
                <dd>
                  <Amounts list={s.openReceivables} short />
                </dd>
                </>}{ap && <><dt>Open payables</dt>
                <dd>
                  <Amounts list={s.payablesOpen} short />
                </dd>
                </>}{ar && <><dt>Needs a person</dt>
                <dd>
                  {waiting} awaiting approval, {review} to review
                </dd>
                <dt>Customers</dt>
                <dd>{s.customers.toLocaleString("en-IN")}</dd>
              </>}</dl>
              <div className="row">
                {ar && <Link className="button" href={`/t/${s.tenant.id}${s.tenant.product==="practice" && member.has("practice.work")?"/practice":""}`}>Receivables (AR)</Link>}
                {ap && <Link className="button secondary-link" href={`/t/${s.tenant.id}/ap`}>Payables (AP)</Link>}
              </div>
            </section>
          );
        })}
      </div>
    </div>
  );
}
