"use client";

import { useEffect, useState } from "react";
import { useParams, usePathname } from "next/navigation";
import { useWorkspace } from "@/components/workspace";
import { I2C } from "@/lib/api";
import { DocFrame, ErrorNote, Loading, useAction, useLoad } from "@/components/ui";

export default function Templates() {
  const { tenant } = useParams();
  const ap=usePathname().endsWith("/ap/templates");
  const [docType, setDocType] = useState(ap?"payment_advice":"invoice");
  const info = useLoad(() => I2C.template(tenant, docType), [tenant, docType]);
  const [body, setBody] = useState("");
  const [preview, setPreview] = useState(null);
  const { name: author, can } = useWorkspace();
  const act = useAction();

  useEffect(() => {
    if (info.data) setBody(info.data.body);
  }, [info.data]);

  const dirty = info.data && body !== info.data.body;
  const runPreview = () => act.run("preview", () => I2C.previewTemplate(tenant, docType, body).then((p) => { setPreview(p); return p; }));
  const publish = () => act.run("save", () => I2C.saveTemplate(tenant, docType, body, author).then((p) => { setPreview((prev) => ({ ...p, html: p.valid ? prev?.html : null })); return p; }), info.reload);

  return (
    <div className="page wide">
      <div className="page-head">
        <div>
          <h1>Document templates</h1>
          <p className="muted">
            Each tenant has its own versioned templates (Jinja syntax). The numbers are computed before the template runs, so a template can
            change the layout and wording but never an amount. A version is checked against a sample before it can go live.
          </p>
        </div>
      </div>
      <div className="row">
        <label>
          Document
          <select value={docType} onChange={(e) => { setDocType(e.target.value); setPreview(null); }}>
            {I2C.docTypes().filter(d=>(d==="payment_advice")===ap).map((d) => <option key={d} value={d}>{I2C.docTypeLabel(d)}</option>)}
          </select>
        </label>
        {info.data ? (
          <span className="muted">
            {info.data.isDefault ? "Using the built-in default" : `Version ${info.data.activeVersion} is live`}
            {info.data.versions.length > 0 ? ` · ${info.data.versions.length} version(s)` : ""}
          </span>
        ) : null}
      </div>
      <ErrorNote error={info.error || act.error} />
      {!info.data ? <Loading /> : (
        <div className="split">
          <div>
            <textarea className="code" spellCheck={false} value={body} onChange={(e) => setBody(e.target.value)} aria-label="Template source" />
            <div className="row">
              <button className="secondary" disabled={!!act.busy} onClick={runPreview}>{act.busy === "preview" ? "Checking…" : "Check and preview"}</button>
              <label>Published by <strong>{author}</strong></label>
              <button disabled={!can("manager") || !!act.busy || !dirty} onClick={publish} title={dirty ? "" : "Edit the template first"}>
                {act.busy === "save" ? "Publishing…" : "Publish new version"}
              </button>
              {dirty ? <button className="link" onClick={() => setBody(info.data.body)}>Discard changes</button> : null}
            </div>
            <details>
              <summary>Variables and filters</summary>
              {docType === "payment_advice" ? (
                <p className="small">tenant (name, brand_color), vendor (name, account, ifsc), payment (end_to_end_id, amount_cents, currency, rail, date, utr), lines (bill_no, bill_date, gross_cents, tds_cents, tds_section, other_deductions_cents, paid_cents).</p>
              ) : (
                <p className="small">tenant (name, logo_url, brand_color, terms, bank), doc.input (invoice_no, invoice_date, due_date, currency, seller, buyer, lines), doc.lines, doc.taxable_cents, doc.cgst_cents, doc.sgst_cents, doc.igst_cents, doc.total_cents, doc.amount_in_words, doc.upi_uri.</p>
              )}
              <p className="small">Filters: <code>money(currency)</code> formats minor units (lakh and crore for INR), <code>pct</code> formats basis points, <code>qr</code> draws a QR code.</p>
            </details>
            {info.data.versions.length > 0 ? (
              <table className="compact">
                <thead><tr><th>Version</th><th>By</th><th>When (UTC)</th><th></th></tr></thead>
                <tbody>
                  {info.data.versions.map((v) => (
                    <tr key={v.version}><td>v{v.version}</td><td>{v.createdBy}</td><td>{v.createdAt}</td><td>{v.active ? <span className="badge good">Live</span> : ""}</td></tr>
                  ))}
                </tbody>
              </table>
            ) : null}
          </div>
          <div>
            {preview && !preview.valid ? <div className="note bad">Not accepted: {preview.message}</div> : null}
            {preview && preview.valid && preview.message ? <div className="note good">Published: {preview.message}</div> : null}
            {preview && preview.html ? <DocFrame html={preview.html} title="Preview" /> : (
              <div className="placeholder">Check and preview renders this draft with one of {tenant}’s real documents.</div>
            )}
          </div>
        </div>
      )}
    </div>
  );
}
