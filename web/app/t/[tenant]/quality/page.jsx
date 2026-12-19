"use client";

import Original from "@/components/original";

import { useState } from "react";
import { useParams } from "next/navigation";
import { Target } from "@/lib/api";
import { ErrorNote, Kpi, Loading, useLoad } from "@/components/ui";
import { Act, Can, Empty, Status, money, pct, words } from "@/components/target";

/** Invoice quality: invoices checked before they go out (order, PO, terms, prices, GST arithmetic, GSTIN, duplicates)
  * with a dispute-risk score. An invoice with defects is released only with a written reason. */
export default function Quality() {
  const { tenant } = useParams();
  const [status, setStatus] = useState("");
  const d = useLoad(() => Target.invoiceQuality(tenant, status || undefined), [tenant, status]);
  const [why, setWhy] = useState({});
  const rows = d.data || [];
  return (
    <div className="page">
      <div className="page-head"><div>
        <h1>Invoice quality</h1>
        <p className="muted">Most deductions start with a wrong invoice. These checks run before an invoice is sent.</p>
      </div>
        <Can perm="billing.release"><Act label="Check the last 7 days" kind="primary" run={async () => { const r = await Target.checkRecent(tenant); return { result: `${r.checked} checked` }; }} after={d.reload} /></Can>
      </div>
      <ErrorNote error={d.error} />
      <div className="kpis">
        <Kpi label="Blocked">{rows.filter((x) => x.status === "blocked").length}</Kpi>
        <Kpi label="Clean">{rows.filter((x) => x.status === "clean").length}</Kpi>
        <Kpi label="Released with a reason">{rows.filter((x) => x.overrideReason).length}</Kpi>
      </div>
      <div className="chips">{["", "blocked", "clean", "released"].map((s) => (
        <button key={s} className={status === s ? "chip active" : "chip"} onClick={() => setStatus(s)}>{s || "all"}</button>))}</div>
      {!d.data ? <Loading /> : rows.length === 0 ? <Empty>No invoices checked yet.</Empty> : (
        <table>
          <thead><tr><th>Invoice</th><th>Customer</th><th className="n">Amount</th><th>Defects</th><th className="n">Dispute risk</th><th>Status</th><th></th></tr></thead>
          <tbody>{rows.map((x) => (
            <tr key={x.invoiceId}>
              <td>{x.invoiceId} · <Original kind="invoices" id={x.invoiceId} /></td><td>{x.customerId}</td><td className="n">{money(x.amountCents, x.currency)}</td>
              <td>{x.defects.length === 0 ? <span className="muted">none</span> : <ul className="plain">{x.defects.map((f, i) => <li key={i}><strong>{words(f.code)}</strong> {f.detail}</li>)}</ul>}</td>
              <td className="n">{pct(x.disputeRisk, 0)}</td>
              <td><Status value={x.status} />{x.releasedBy && <div className="muted">{x.releasedBy}: {x.overrideReason}</div>}</td>
              <td>{x.status === "blocked" && <Can perm="billing.release">
                <input placeholder="Reason to release anyway (10+ characters)" value={why[x.invoiceId] || ""} onChange={(e) => setWhy({ ...why, [x.invoiceId]: e.target.value })} />
                <Act label="Release" run={() => Target.releaseInvoice(tenant, x.invoiceId, why[x.invoiceId] || undefined)} after={d.reload} />
              </Can>}</td>
            </tr>))}</tbody>
        </table>
      )}
    </div>
  );
}
