"use client";

import { I2C } from "@/lib/api";
import { ErrorNote, Loading, Money, useLoad } from "@/components/ui";

export default function ApprovalsPage() {
  const rows = useLoad(() => I2C.adminApprovals(), []);
  return (
    <div className="page">
      <div className="page-head">
        <div>
          <h1>Approvals</h1>
          <p className="muted">Who approved what, across all tenants: large receipts and every payment run. Newest first, times in UTC.</p>
        </div>
        <div className="actions"><button className="secondary" onClick={rows.reload}>Refresh</button></div>
      </div>
      <ErrorNote error={rows.error} />
      {rows.loading && !rows.data ? <Loading /> : null}
      {rows.data && rows.data.length === 0 ? <p className="muted">Nothing has been approved yet.</p> : null}
      {rows.data && rows.data.length > 0 ? (
        <table>
          <thead><tr><th>When</th><th>What</th><th>Approver</th><th className="n">Amount</th></tr></thead>
          <tbody>
            {rows.data.map((a, i) => (
              <tr key={a.subject + i}>
                <td className="nowrap">{a.at}</td>
                <td className="mono small">{a.subject}</td>
                <td>{a.approver}</td>
                <td className="n"><Money cents={a.amountCents} currency={a.currency} /></td>
              </tr>
            ))}
          </tbody>
        </table>
      ) : null}
    </div>
  );
}
