"use client";

import { useWorkspace } from "@/components/workspace";
import Link from "next/link";
import { Suspense, useEffect, useMemo, useState } from "react";
import { useRouter, useSearchParams } from "next/navigation";
import { I2C } from "@/lib/api";
import { ActionLog, ErrorNote, Loading, useAction, useLoad } from "@/components/ui";

const allSteps = [
  ["company", "Company"],
  ["bank", "Bank account"],
  ["customers", "Customers"],
  ["invoices", "Open invoices"],
  ["vendors", "Vendors"],
  ["bills", "Open bills"],
  ["score", "Go live"],
];

export default function Page() {
  return (
    <Suspense fallback={<div className="page"><Loading /></div>}>
      <Onboard />
    </Suspense>
  );
}

/** Set up a new company in a few minutes: details, a bank account, then customers, open invoices, vendors and bills from
 *  CSV. Every file is checked in the browser with the import's own rules (Scala.js) before anything is sent. */
function Onboard() {
  const sp = useSearchParams();
  const router = useRouter();
  const tenant = sp.get("tenant") || "";
  const {modules=[]}=useWorkspace();
  const steps=allSteps.filter(([id])=>["customers","invoices"].includes(id)?modules.includes("ar"):["vendors","bills"].includes(id)?modules.includes("ap"):true);
  const requested = sp.get("step") || (tenant ? "bank" : "company");
  const step=steps.some(([id])=>id===requested)?requested:"bank";
  const status = useLoad(() => (tenant ? I2C.onboarding(tenant) : Promise.resolve(null)), [tenant]);
  if(!modules.length) return <Link href="/">Choose a paid module before onboarding</Link>;
  const go = (s, t = tenant) => router.replace(`/onboard?tenant=${encodeURIComponent(t)}&step=${s}`, { scroll: false });
  const done = (name) => status.data?.steps.find((x) => x.status === name)?.n === 1;
  const next = (s) => steps[steps.findIndex(([k]) => k === s) + 1]?.[0] || "score";

  return (
    <div className="page">
      <div className="page-head">
        <div>
          <h1>Onboard a company</h1>
          <p className="muted">
            About ten minutes with your exports from Tally, Zoho, SAP or Excel. Each file is checked here before it is sent, with the same
            rules the server applies, so what the preview accepts is what gets imported.
          </p>
        </div>
      </div>
      <ol className="stepper">
        {steps.map(([k, label], i) => (
          <li key={k} className={`${k === step ? "on" : ""} ${(k === "company" && tenant) || done(k) ? "done" : ""}`}>
            <button className="link" disabled={!tenant && k !== "company"} onClick={() => go(k)}>
              <span className="step-n">{(k === "company" && tenant) || done(k) ? "✓" : i + 1}</span> {label}
            </button>
          </li>
        ))}
      </ol>
      <ErrorNote error={status.error} />
      {step === "company" ? (
        tenant ? <p className="note good">Company <strong>{tenant}</strong> is set up. <button className="link" onClick={() => go("bank")}>Continue</button></p>
          : <CompanyStep onCreated={(t) => go("bank", t.id)} />
      ) : null}
      {tenant && status.data ? (
        <>
          {step === "bank" ? <BankStep tenant={status.data.tenant} count={status.data.bankAccounts} onAdded={status.reload} onNext={() => go(next("bank"))} /> : null}
          {["customers", "invoices", "vendors", "bills"].includes(step) ? (
            <ImportStep key={step} kind={step} tenant={status.data.tenant} existing={status.data[step]}
              onImported={status.reload} onNext={() => go(next(step))} optional={step === "vendors" || step === "bills"} />
          ) : null}
          {step === "score" ? <GoLive status={status.data} onDone={status.reload} /> : null}
        </>
      ) : null}
    </div>
  );
}

function Field({ label, name, form, set, errors, hint, ...rest }) {
  const e = errors.find((x) => x.field === name);
  return (
    <label className={e ? "invalid" : ""}>
      {label}
      <input value={form[name] || ""} onChange={(ev) => set({ ...form, [name]: ev.target.value })} aria-invalid={!!e} {...rest} />
      {e ? <span className="note-inline bad">{e.message}</span> : hint ? <span className="small muted">{hint}</span> : null}
    </label>
  );
}

function CompanyStep({ onCreated }) {
  const [form, setForm] = useState({ country: "IN", baseCurrency: "INR", invoiceTerms: "Payment due in 30 days. Quote the invoice number in your NEFT/RTGS/UPI remarks." });
  const [touched, setTouched] = useState(false);
  const act = useAction();
  const errors = touched ? Array.from(I2C.checkTenant(form)) : [];
  const set = (f) => {
    setTouched(true);
    // the state code and PAN are inside the GSTIN
    const g = (f.gstin || "").trim().toUpperCase();
    if (g.length >= 12 && g !== (form.gstin || "").trim().toUpperCase()) f = { ...f, stateCode: g.slice(0, 2), pan: g.slice(2, 12) };
    setForm(f);
  };
  const submit = (e) => {
    e.preventDefault();
    setTouched(true);
    if (I2C.checkTenant(form).length > 0) return;
    act.run("create", () => I2C.createTenant(form), onCreated);
  };
  const p = { form, set, errors };
  return (
    <form className="panel form-grid" onSubmit={submit}>
      <Field label="Company id" name="id" hint="lower-case, e.g. kirti-foods; used in links and files" {...p} />
      <Field label="Legal name" name="name" {...p} />
      <Field label="Country" name="country" maxLength={2} {...p} />
      <Field label="Base currency" name="baseCurrency" maxLength={3} {...p} />
      <Field label="GSTIN" name="gstin" hint="checked with the GSTN check digit" {...p} />
      <Field label="PAN" name="pan" {...p} />
      <Field label="Address" name="addressLine1" {...p} />
      <Field label="City" name="city" {...p} />
      <Field label="PIN" name="pin" {...p} />
      <Field label="State code" name="stateCode" hint="from the GSTIN" {...p} />
      <Field label="UPI address for invoices" name="upiVpa" hint="printed as a pay-by-QR" {...p} />
      <Field label="Invoice terms" name="invoiceTerms" {...p} />
      <div className="form-actions">
        <button type="submit" disabled={!!act.busy || errors.length > 0}>{act.busy ? "Creating…" : "Create company"}</button>
        <ErrorNote error={act.error} />
      </div>
    </form>
  );
}

function BankStep({ tenant, count, onAdded, onNext }) {
  const [form, setForm] = useState({ currency: tenant.baseCurrency, channel: "upload", defaultForPayments: count === 0 });
  const [touched, setTouched] = useState(false);
  const act = useAction();
  const errors = touched ? Array.from(I2C.checkBankAccount(form)) : [];
  const set = (f) => { setTouched(true); setForm(f); };
  const p = { form, set, errors };
  const submit = (e) => {
    e.preventDefault();
    setTouched(true);
    if (I2C.checkBankAccount(form).length > 0) return;
    act.run("add", () => I2C.addBankAccount(tenant.id, form), () => { onAdded(); setForm({ currency: tenant.baseCurrency, channel: "upload", defaultForPayments: false }); setTouched(false); });
  };
  return (
    <>
      {count > 0 ? <p className="note good">{count} bank account(s) added. Add another (for example a USD EEFC account) or continue.</p> : null}
      <form className="panel form-grid" onSubmit={submit}>
        <Field label="Account name" name="accountId" hint="e.g. hdfc-current" {...p} />
        <Field label="Bank" name="bankName" {...p} />
        <Field label="Account number or IBAN" name="accountNo" {...p} />
        <Field label="IFSC or BIC" name="bankId" {...p} />
        <Field label="Currency" name="currency" maxLength={3} {...p} />
        <label>How statements and payment files move
          <select value={form.channel} onChange={(e) => set({ ...form, channel: e.target.value })}>
            {Array.from(I2C.bankChannels()).map((c) => <option key={c} value={c}>{channelLabel[c] || c}</option>)}
          </select>
        </label>
        <label className="check">
          <input type="checkbox" checked={!!form.defaultForPayments} onChange={(e) => set({ ...form, defaultForPayments: e.target.checked })} />
          Pay vendors from this account
        </label>
        <div className="form-actions">
          <button type="submit" disabled={!!act.busy}>{act.busy ? "Adding…" : "Add account"}</button>
          <button type="button" className="secondary" disabled={count === 0} onClick={onNext}>Continue</button>
          <ErrorNote error={act.error} />
        </div>
      </form>
      <p className="muted small">
        Start with “Upload”: download statements from net banking and drop them on the Bank files page. Host-to-host SFTP and bank APIs need
        the bank’s own onboarding and credentials; the account works the same way once they are in place.
      </p>
    </>
  );
}
const channelLabel = {
  upload: "Upload (download from net banking)",
  h2h_sftp: "Host-to-host SFTP",
  bank_api: "Bank API",
  swift_service_bureau: "SWIFT service bureau",
  account_aggregator: "Account Aggregator (read only)",
};

const kindText = {
  customers: ["Customers", "Who you sell to. Credit limits, virtual accounts and UPI addresses help match their payments automatically."],
  invoices: ["Open invoices", "Unpaid (and optionally recent paid) invoices from your accounting system. Paid history improves the risk scores."],
  vendors: ["Vendors", "Who you pay. Bank details are checked here (IFSC, BIC, PAN inside the GSTIN) and again before any payment file is built."],
  bills: ["Open bills", "Vendor bills to pay. Duplicate vendor bill numbers are refused."],
};

function ImportStep({ kind, tenant, existing, onImported, onNext, optional }) {
  const [csv, setCsv] = useState("");
  const [fileName, setFileName] = useState("");
  const needs = kind === "invoices" ? "customers" : kind === "bills" ? "vendors" : null;
  const known = useLoad(() => (needs ? I2C.knownIds(tenant.id, needs) : Promise.resolve([])), [tenant.id, needs]);
  const check = useMemo(
    () => (csv.trim() && known.data ? I2C.checkImport(kind, csv, tenant.baseCurrency, known.data) : null),
    [csv, kind, tenant.baseCurrency, known.data],
  );
  const act = useAction();
  const [result, setResult] = useState(null);
  useEffect(() => setResult(null), [csv]);
  const [title, help] = kindText[kind];

  const readFile = (f) => {
    if (!f) return;
    if (f.size > 20 * 1024 * 1024) { setCsv(""); setFileName(`${f.name} is over 20 MB: split it into parts`); return; }
    setFileName(f.name);
    f.text().then(setCsv);
  };
  const sample = () => {
    const url = URL.createObjectURL(new Blob([I2C.importSample(kind)], { type: "text/csv" }));
    const a = document.createElement("a");
    a.href = url; a.download = `${kind}-sample.csv`; a.click();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  };
  const upload = () => act.run("import", () => I2C.importCsv(tenant.id, kind, csv), (r) => { setResult(r); if (r && r.accepted > 0) onImported(); });

  return (
    <div className="panel">
      <h2 className="flush">{title}</h2>
      <p className="muted">{help} {existing > 0 ? <strong>{existing.toLocaleString("en-IN")} already imported.</strong> : null}</p>
      <p className="small">
        Columns: {Array.from(I2C.importColumns(kind)).map((c) => (
          <code key={c} className={Array.from(I2C.importRequired(kind)).includes(c) ? "req" : ""}>{c}</code>
        ))}{" "}
        <span className="muted">(bold ones are required; amounts like 1,18,000.00; dates YYYY-MM-DD or DD/MM/YYYY)</span>
      </p>
      <div className="row">
        <label className="file">CSV file
          <input type="file" accept=".csv,text/csv" onChange={(e) => readFile(e.target.files?.[0])} />
        </label>
        <button type="button" className="secondary" onClick={sample}>Download sample</button>
        {fileName ? <span className="muted small">{fileName}</span> : null}
      </div>
      <details>
        <summary>Or paste CSV</summary>
        <textarea className="code paste" value={csv} onChange={(e) => { setCsv(e.target.value); setFileName(""); }} placeholder={I2C.importSample(kind)} />
      </details>
      <ErrorNote error={known.error} />

      {check ? (
        <div className="check-result">
          {check.errorCount === 0 ? (
            <p className="note good">{check.rows.toLocaleString("en-IN")} row(s) look right.</p>
          ) : (
            <>
              <p className="note bad">{check.errorCount} problem(s) to fix before importing. Nothing has been sent.</p>
              <table className="compact">
                <thead><tr><th className="n">Line</th><th>Column</th><th>Problem</th></tr></thead>
                <tbody>
                  {Array.from(check.errors).slice(0, 50).map((e, i) => (
                    <tr key={i}><td className="n">{e.line || ""}</td><td className="mono">{e.field}</td><td>{e.message}</td></tr>
                  ))}
                </tbody>
              </table>
              {check.errorCount > 50 ? <p className="muted small">First 50 shown.</p> : null}
            </>
          )}
          {check.preview.length > 0 ? (
            <details open={check.errorCount === 0}>
              <summary>Preview of the first rows</summary>
              <div className="scroll-x">
                <table className="compact">
                  <thead><tr>{Array.from(check.columns).map((c) => <th key={c}>{c}</th>)}</tr></thead>
                  <tbody>
                    {Array.from(check.preview).map((r, i) => (
                      <tr key={i}>{Array.from(check.columns).map((c) => <td key={c}>{r[c]}</td>)}</tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </details>
          ) : null}
        </div>
      ) : null}

      {result ? (
        result.errors.length === 0 ? <p className="note good">{result.message}.</p> : (
          <div className="note bad">
            {result.message}
            <ul>{result.errors.slice(0, 20).map((e, i) => <li key={i}>line {e.line}, {e.field}: {e.message}</li>)}</ul>
          </div>
        )
      ) : null}
      <ErrorNote error={act.error} />
      <div className="row">
        <button disabled={!check || check.errorCount > 0 || !!act.busy || (result && result.accepted > 0)} onClick={upload}>
          {act.busy ? "Importing…" : `Import ${check ? check.rows.toLocaleString("en-IN") : ""} ${kind}`}
        </button>
        <button className="secondary" disabled={!optional && existing === 0 && !(result && result.accepted > 0)} onClick={onNext}>
          {optional && existing === 0 ? "Skip for now" : "Continue"}
        </button>
      </div>
    </div>
  );
}

function GoLive({ status, onDone }) {
  const act = useAction();
  const t = status.tenant;
  const {modules=[]}=useWorkspace();
  const ar=modules.includes("ar");
  const ap=modules.includes("ap");
  return (
    <div className="panel">
      <h2 className="flush">Go live</h2>
      <ul className="checklist">
        <li className={status.bankAccounts ? "ok" : ""}>{status.bankAccounts} bank account(s)</li>
        {ar && <li className={status.customers ? "ok" : ""}>{status.customers.toLocaleString("en-IN")} customers, {status.invoices.toLocaleString("en-IN")} invoices</li>}
        {ap && <li className={status.vendors ? "ok" : ""}>{status.vendors.toLocaleString("en-IN")} vendors, {status.bills.toLocaleString("en-IN")} bills</li>}
        {ar && <li className={status.scored ? "ok" : ""}>{status.scored ? `${status.scored.toLocaleString("en-IN")} customers scored for churn and credit risk` : "Customers not scored yet"}</li>}
      </ul>
      <div className="row">
        {ar && <button disabled={!!act.busy || status.customers === 0} onClick={() => act.run("score", () => I2C.scoreCustomers(t.id), onDone)}>
          {act.busy ? "Scoring…" : status.scored ? "Score again" : "Score customers"}
        </button>}
        <Link className="button secondary-link" href={`/t/${t.id}${ar?"":"/ap"}/bank`}>Upload a bank statement</Link>
        <Link className="button secondary-link" href={`/t/${t.id}${ar?"":"/ap"}/attention`}>Open Needs attention</Link>
      </div>
      <ActionLog result={act.result} onClose={act.clear} />
      <ErrorNote error={act.error} />
    </div>
  );
}
