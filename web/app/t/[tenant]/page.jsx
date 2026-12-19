"use client";

import Link from "next/link";
import { useParams } from "next/navigation";
import { useWorkspace } from "@/components/workspace";
import { I2C } from "@/lib/api";
import { ActionLog, Amounts, ErrorNote, Kpi, Loading, useAction, useLoad } from "@/components/ui";

export default function Overview() {
  const { tenant } = useParams();
  const s = useLoad(() => I2C.summary(tenant), [tenant]);
  const { can } = useWorkspace();
  const act = useAction();
  if (s.error) return <div className="page"><ErrorNote error={s.error} /></div>;
  if (!s.data) return <div className="page"><Loading /></div>;
  const d = s.data;
  const count = (st) => d.receipts.find((r) => r.status === st)?.n || 0;
  const total = d.receipts.reduce((a, r) => a + r.n, 0);
  return (
    <div className="page">
      <div className="page-head">
        <div>
          <h1>{d.tenant.name}</h1>
          <p className="muted">
            Base currency {d.tenant.baseCurrency}
            {d.tenant.gstin ? ` · GSTIN ${d.tenant.gstin}` : ""} · {d.bankFiles} bank file(s) in the inbox
          </p>
        </div>
        <div className="actions">
          <Link className="button secondary-link" href={`/t/${tenant}/collections`}>Follow up with AP</Link>
          <button disabled={!can("operator") || !!act.busy} onClick={() => act.run("cash", () => I2C.runCashApplication(tenant), s.reload)}>
            {act.busy === "cash" ? "Running cash application…" : "Run cash application"}
          </button>
        </div>
      </div>
      <ErrorNote error={act.error} />
      <ActionLog result={act.result} onClose={act.clear} />

      <h2>Receivables</h2>
      <div className="kpis">
        <Kpi label="Receipts processed" hint={`${count("posted")} posted automatically`}>{total}</Kpi>
        <Kpi label="Awaiting approval" hint="over the gateway limit">
          <Link href={`/t/${tenant}/receipts?status=awaiting_approval`}>{count("awaiting_approval")}</Link>
        </Kpi>
        <Kpi label="Needs review" hint="routed to an analyst">
          <Link href={`/t/${tenant}/receipts?status=needs_review`}>{count("needs_review")}</Link>
        </Kpi>
        <Kpi label="Received">
          <Amounts list={d.receivedByCurrency} short />
        </Kpi>
        <Kpi label="Open receivables">
          <Amounts list={d.openReceivables} short />
        </Kpi>
        <Kpi label="TDS withheld by customers" hint="to match against Form 26AS">
          <Amounts list={d.tdsReceivable} />
        </Kpi>
        <Kpi label="Open deductions">
          <Amounts list={d.deductionsOpen} />
        </Kpi>
      </div>

      <h2>Payables</h2>
      <div className="kpis">
        <Kpi label="Bills open">{d.billsDue}</Kpi>
        <Kpi label="Open payables">
          <Amounts list={d.payablesOpen} short />
        </Kpi>
        <Kpi label="Payment runs">
          {d.paymentRuns.length === 0 ? (
            <span className="muted">None yet</span>
          ) : (
            d.paymentRuns.map((r) => `${r.n} ${I2C.statusLabel(r.status).toLowerCase()}`).join(", ")
          )}
        </Kpi>
        <Kpi label="TDS deducted from vendors" hint="deposit by the 7th">
          <Amounts list={d.tdsPayable} />
        </Kpi>
      </div>
    </div>
  );
}
