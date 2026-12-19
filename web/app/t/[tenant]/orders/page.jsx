"use client";

import Link from "next/link";
import { Suspense } from "react";
import { useParams, useRouter, useSearchParams } from "next/navigation";
import { useWorkspace } from "@/components/workspace";
import { I2C } from "@/lib/api";
import { ActionLog, Badge, ErrorNote, Loading, Money, useAction, useLoad } from "@/components/ui";
import { OverrideForm } from "@/components/risk";

const filters = [
  ["", "All open"],
  ["pending_credit", "Waiting for credit check"],
  ["held", "Credit hold"],
  ["prepay_requested", "Prepayment asked"],
  ["approved_with_conditions", "Approved with conditions"],
  ["approved", "Approved"],
];

export default function Page() {
  return (
    <Suspense fallback={<div className="page"><Loading /></div>}>
      <Orders />
    </Suspense>
  );
}

function Orders() {
  const { tenant } = useParams();
  const router = useRouter();
  const status = useSearchParams().get("status") || "";
  const orders = useLoad(() => I2C.orders(tenant, status || undefined), [tenant, status]);
  const { can } = useWorkspace();
  const act = useAction();
  return (
    <div className="page wide">
      <div className="page-head">
        <div>
          <h1>Orders</h1>
          <p className="muted">
            New orders get a credit decision before they ship: approve, approve with conditions, hold, or ask for prepayment, with the
            reasons. A person can release or change any hold.
          </p>
        </div>
        <div className="actions">
          <button disabled={!can("operator") || !!act.busy} onClick={() => act.run("orders", () => I2C.decideOrders(tenant), orders.reload)}>
            {act.busy ? "Checking…" : "Credit-check new orders"}
          </button>
        </div>
      </div>
      <ErrorNote error={act.error || orders.error} />
      <ActionLog result={act.result} onClose={act.clear} />
      <div className="chips" role="tablist">
        {filters.map(([v, label]) => (
          <button key={v} role="tab" aria-selected={status === v} className={status === v ? "chip on" : "chip"}
            onClick={() => router.replace(v ? `?status=${v}` : "?", { scroll: false })}>{label}</button>
        ))}
      </div>
      {orders.loading && !orders.data ? <Loading /> : null}
      {orders.data && orders.data.length === 0 ? <p className="muted">No orders here.</p> : null}
      {orders.data && orders.data.length > 0 ? (
        <table>
          <thead><tr><th>Order</th><th>Customer</th><th className="n">Amount</th><th>Status</th><th>Why</th><th>Decide</th></tr></thead>
          <tbody>
            {orders.data.map((o) => (
              <tr key={o.orderId}>
                <td className="mono">{o.orderId}<div className="muted small">{o.orderDate}</div></td>
                <td><Link href={`/t/${tenant}/customers/${encodeURIComponent(o.customerId)}`}>{o.customerName}</Link></td>
                <td className="n"><Money cents={o.amountCents} currency={o.currency} /></td>
                <td><Badge status={o.status} />{o.decidedBy ? <div className="muted small">by {o.decidedBy}</div> : null}</td>
                <td className="small">
                  {o.decision ? (
                    <>
                      {o.decision.reasons.slice(0, 2).map((r) => <div key={r}>{r}</div>)}
                      {o.decision.conditions.map((r) => <div key={r} className="muted">→ {r}</div>)}
                    </>
                  ) : <span className="muted">not checked yet</span>}
                </td>
                <td><OverrideForm tenant={tenant} order={o} onDone={orders.reload} /></td>
              </tr>
            ))}
          </tbody>
        </table>
      ) : null}
      {orders.data && orders.data.length >= 300 ? <p className="muted small">Showing the first 300; filter by status to see the rest.</p> : null}
    </div>
  );
}
