"use client";

import Original from "@/components/original";

import { useState } from "react";
import { useParams } from "next/navigation";
import { I2C } from "@/lib/api";
import { DocFrame, DownloadHtml, Drawer, ErrorNote, Loading, Money, useLoad } from "@/components/ui";

export default function Invoices() {
  const { tenant } = useParams();
  const invoices = useLoad(() => I2C.invoices(tenant), [tenant]);
  const [open, setOpen] = useState(null);
  const [showAll, setShowAll] = useState(true);
  const rows = (invoices.data || []).filter((i) => showAll || i.printable);
  const hidden = (invoices.data || []).length - (invoices.data || []).filter((i) => i.printable).length;

  return (
    <div className="page">
      <div className="page-head">
        <div>
          <h1>Invoices</h1>
          <p className="muted">Open the original file or view the invoice generated from ledger data.</p>
        </div>
      </div>
      <ErrorNote error={invoices.error} />
      {hidden > 0 ? (
        <label className="check">
          <input type="checkbox" checked={showAll} onChange={(e) => setShowAll(e.target.checked)} />
          Show {hidden} ledger-only invoice(s) without line items
        </label>
      ) : null}
      {invoices.loading && !invoices.data ? <Loading /> : null}
      {rows.length > 0 ? (
        <table>
          <thead>
            <tr>
              <th>Invoice</th><th>File</th><th>Customer</th><th>Date</th><th>Due</th><th className="n">Amount</th><th className="n">Open</th><th></th>
            </tr>
          </thead>
          <tbody>
            {rows.map((i) => (
              <tr key={i.invoiceId}>
                <td className="mono">{i.invoiceId}</td><td><Original kind="invoices" id={i.invoiceId} /></td>
                <td>{i.customerName}</td>
                <td>{i.invoiceDate}</td>
                <td>{i.dueDate}</td>
                <td className="n"><Money cents={i.amountCents} currency={i.currency} /></td>
                <td className="n">{i.openCents === 0 ? <span className="badge good">Paid</span> : <Money cents={i.openCents} currency={i.currency} />}</td>
                <td>
                  {i.printable ? <button className="link" onClick={() => setOpen(i.invoiceId)}>Generated copy</button> : null}{" "}
                  {i.openCents > 0 ? <a className="link" href={`/t/${tenant}/requests?invoice=${encodeURIComponent(i.invoiceId)}`}>Request payment</a> : null}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      ) : null}
      {open ? <InvoiceDrawer tenant={tenant} id={open} onClose={() => setOpen(null)} /> : null}
    </div>
  );
}

function InvoiceDrawer({ tenant, id, onClose }) {
  const doc = useLoad(() => I2C.invoiceHtml(tenant, id), [tenant, id]);
  return (
    <Drawer title={id} onClose={onClose}>
      <ErrorNote error={doc.error} />
      {doc.data ? (
        <>
          <div className="actions right"><DownloadHtml html={doc.data.html} name={`${id}.html`} /></div>
          <DocFrame html={doc.data.html} title={`Invoice ${id}`} />
        </>
      ) : <Loading what="Rendering" />}
    </Drawer>
  );
}
