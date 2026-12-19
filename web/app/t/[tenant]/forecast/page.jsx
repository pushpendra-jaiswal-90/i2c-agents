"use client";

import Original from "@/components/original";

import { useParams } from "next/navigation";
import { Target } from "@/lib/api";
import { ErrorNote, Kpi, Loading, useLoad } from "@/components/ui";
import { Act, Can, Empty, Status, money } from "@/components/target";

/** Cash forecast for the next 13 weeks, built from open invoices and each customer's own pay pattern, with a range
  * and a backtest. Below it, the collections worklist ordered by expected lateness and amount. */
export default function Forecast() {
  const { tenant } = useParams();
  const f = useLoad(() => Target.forecast(tenant), [tenant]);
  const w = useLoad(() => Target.worklist(tenant), [tenant]);
  const fc = f.data;
  const weeks = fc && fc.forecast ? fc.forecast.weeks || [] : [];
  const ccy = fc ? fc.currency : "INR";
  const total = weeks.reduce((a, x) => a + x.expected_cents, 0);
  const runs = fc && fc.backtest ? fc.backtest.runs || [] : [];
  const items = w.data ? w.data.items || [] : [];
  return (
    <div className="page">
      <div className="page-head"><div>
        <h1>Cash forecast</h1>
        <p className="muted">Expected receipts by week, with a low and high case. {fc && <>Built {fc.createdAt}, as of {fc.asOf}.</>}</p>
      </div>
        <Can perm="forecast.read"><Act label="Rebuild forecast" kind="primary" run={() => Target.runForecast(tenant)} after={() => { f.reload(); w.reload(); }} /></Can>
      </div>
      <ErrorNote error={f.error || w.error} />
      {f.loading && !fc ? <Loading /> : !fc ? <Empty>No forecast yet. Rebuild it to see the next 13 weeks.</Empty> : <>
        <div className="kpis">
          <Kpi label="Expected, all weeks">{money(total, ccy)}</Kpi>
          <Kpi label="Weeks">{weeks.length}</Kpi>
          {runs.length > 0 && <Kpi label="Backtest runs" hint="Past forecasts compared with what came in">{runs.length}</Kpi>}
        </div>
        <table>
          <thead><tr><th>Week starting</th><th className="n">Low</th><th className="n">Expected</th><th className="n">High</th><th className="n">From open invoices</th><th className="n">From run rate</th></tr></thead>
          <tbody>{weeks.map((x) => (
            <tr key={x.week}><td>{x.starts}</td><td className="n">{money(x.low_cents, ccy)}</td><td className="n"><strong>{money(x.expected_cents, ccy)}</strong></td>
              <td className="n">{money(x.high_cents, ccy)}</td><td className="n">{money(x.from_open_cents, ccy)}</td><td className="n">{money(x.from_run_rate_cents, ccy)}</td></tr>))}</tbody>
        </table>
        {runs.length > 0 && <details><summary>Backtest</summary><pre className="letter">{JSON.stringify(runs, null, 2)}</pre></details>}
      </>}
      <section className="panel">
        <h2>Collections worklist</h2>
        <p className="muted">Ordered by priority: amount, expected lateness and credit band. {w.data && !w.data.forecastAvailable && "Build a forecast to add expected pay dates."}</p>
        {!w.data ? <Loading /> : items.length === 0 ? <Empty>Nothing open.</Empty> : (
          <table>
            <thead><tr><th>Customer</th><th>Invoice</th><th className="n">Open</th><th>Due</th><th className="n">Days late</th><th>Expected pay date</th><th>Band</th><th>Status</th><th className="n">Priority</th></tr></thead>
            <tbody>{items.slice(0, 200).map((x) => (
              <tr key={x.invoiceId}><td>{x.customer}</td><td>{x.invoiceId} · <Original kind="invoices" id={x.invoiceId} /></td><td className="n">{money(x.openCents, x.currency)}</td><td>{x.dueDate}</td>
                <td className="n">{x.daysLate > 0 ? x.daysLate : "-"}</td><td>{x.expectedPayDate || "-"}{x.expectedDaysLate > 0 && <span className="muted"> ({x.expectedDaysLate} late)</span>}</td>
                <td>{x.creditBand || "-"}</td><td>{x.promised ? <span className="badge good">promised</span> : <Status value={x.status} />}</td>
                <td className="n">{typeof x.priority === "number" ? x.priority.toFixed(1) : x.priority}</td></tr>))}</tbody>
          </table>
        )}
        {items.length > 200 && <p className="muted">Showing the first 200 of {items.length}.</p>}
      </section>
    </div>
  );
}
