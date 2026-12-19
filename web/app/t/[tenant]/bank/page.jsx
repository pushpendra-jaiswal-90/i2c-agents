"use client";

import { useRef, useState } from "react";
import { useParams } from "next/navigation";
import { useWorkspace } from "@/components/workspace";
import { I2C } from "@/lib/api";
import { ErrorNote, Loading, useAction, useLoad } from "@/components/ui";

const formats = [
  ["ISO 20022 camt.052 / camt.053 / camt.054", ".xml", "Intraday, end-of-day and credit notifications; structured remittance and TDS"],
  ["ISO 20022 pacs.008", ".xml", "Incoming cross-border SWIFT payments (CBPR+), with UETR and charges"],
  ["SWIFT MT940 / MT942", ".sta, .940", "Statements from Indian and international banks"],
  ["SWIFT MT103", ".fin", "Single customer credit transfers with UETR and charges"],
  ["UPI and bank API notifications (JSON)", ".json", "Razorpay, Cashfree, NPCI-style UPI callbacks, bank credit alerts; field maps in config/event-profiles"],
  ["Indian bank CSV / TSV", ".csv, .tsv", "Net-banking exports; columns detected, or a profile in config/bank-profiles"],
  ["BAI2 and EDI 820", ".bai, .820", "US lockbox files and remittance advice"],
];

export default function BankFiles() {
  const { tenant } = useParams();
  const files = useLoad(() => I2C.bankFiles(tenant), [tenant]);
  const { can } = useWorkspace();
  const act = useAction();
  const input = useRef(null);
  const [added, setAdded] = useState(null);

  const upload = async (file) => {
    if (!file) return;
    const content = await file.text();
    const r = await act.run("upload", () => I2C.uploadBankFile(tenant, file.name, content), files.reload);
    if (r) setAdded(r);
    if (input.current) input.current.value = "";
  };

  return (
    <div className="page">
      <div className="page-head">
        <div>
          <h1>Bank files</h1>
          <p className="muted">
            Statements and notifications in this tenant’s inbox. The format is detected from the content, whatever the file is called.
            An upload, or a file dropped into the inbox, is picked up at once; a payment reported twice (a UPI webhook and the statement,
            intraday and end of day) is counted once.
          </p>
        </div>
        <div className="actions">
          {can("operator") && <label className="button">
            {act.busy === "upload" ? "Uploading…" : "Upload a bank file"}
            <input ref={input} type="file" hidden onChange={(e) => upload(e.target.files[0])}
              accept=".xml,.sta,.940,.fin,.json,.csv,.tsv,.txt,.bai,.bai2,.820" />
          </label>}
        </div>
      </div>
      <ErrorNote error={act.error || files.error} />
      {added ? (
        <div className="note good">
          Added {added.name}, read as {added.format}. New payments in it are matched now: see Detected payments.
        </div>
      ) : null}
      {files.loading && !files.data ? <Loading /> : null}
      {files.data ? (
        files.data.length === 0 ? <p className="muted">The inbox is empty.</p> : (
          <table>
            <thead>
              <tr><th>File</th><th>Read as</th><th className="n">Size</th><th>Received</th></tr>
            </thead>
            <tbody>
              {files.data.map((f) => (
                <tr key={f.name}>
                  <td className="mono">{f.name}</td>
                  <td>{f.format}</td>
                  <td className="n">{(f.bytes / 1024).toFixed(1)} KB</td>
                  <td className="muted">{f.modified} UTC</td>
                </tr>
              ))}
            </tbody>
          </table>
        )
      ) : null}

      <h2>Formats read</h2>
      <table className="compact">
        <thead><tr><th>Format</th><th>Usually named</th><th>Used for</th></tr></thead>
        <tbody>
          {formats.map(([f, ext, use]) => (
            <tr key={f}><td>{f}</td><td className="mono">{ext}</td><td className="muted">{use}</td></tr>
          ))}
        </tbody>
      </table>
      <p className="muted small">
        In production these files arrive over each bank’s channel (host-to-host SFTP, bank API, SWIFT service bureau or a PSP webhook)
        instead of an upload. The parsing and matching are the same.
      </p>
    </div>
  );
}
