"use client";

import Link from "next/link";
import { useState } from "react";
import { I2C } from "@/lib/api";
import { ActionLog, ErrorNote, useAction } from "@/components/ui";

const blank = { tenant: "synth-test", customers: "2000", months: "24", receipts: "1500", seed: "42" };
const fields = [
  ["tenant", "Tenant id", "Must start with synth-. It is replaced wholesale."],
  ["customers", "Customers", "10 to 20,000"],
  ["months", "Months of history", "3 to 36"],
  ["receipts", "Bank receipts", "0 to 10,000, written as bank files in several formats"],
  ["seed", "Seed", "Same seed, same data"],
];

export default function SyntheticPage() {
  const [form, setForm] = useState(blank);
  const act = useAction();
  const problems = I2C.checkSynth(form);
  const big = Number(form.customers.replace(/,/g, "")) > 5000;

  return (
    <div className="page">
      <div className="page-head">
        <div>
          <h1>Synthetic data</h1>
          <p className="muted">
            Builds a test tenant with realistic customers, invoices, deductions, orders, vendors and bills, plus bank files and a gold answer file for the evaluation.
            Behaviours are mixed on purpose (steady, growing, churning, slow payers, deteriorating) and labels are noisy, so risk scores can be measured honestly.
          </p>
        </div>
      </div>
      <form onSubmit={(e) => { e.preventDefault(); act.run("synth", () => I2C.adminSynth(form)); }}>
        <div className="form-grid">
          {fields.map(([k, l, hint]) => (
            <label key={k}>{l}
              <input value={form[k]} onChange={(e) => setForm({ ...form, [k]: e.target.value })} inputMode={k === "tenant" ? "text" : "numeric"} />
              <span className="muted small">{hint}</span>
            </label>
          ))}
        </div>
        {problems.length > 0 ? <div className="note bad">{problems.join("; ")}</div> : null}
        <div className="row">
          <button type="submit" disabled={problems.length > 0 || !!act.busy}>{act.busy ? "Generating…" : "Generate"}</button>
          {big ? <span className="muted small">Large tenants take a minute or two.</span> : null}
        </div>
      </form>
      <ErrorNote error={act.error} />
      <ActionLog result={act.result} onClose={act.clear} />
      {act.result?.ok ? (
        <p>
          <Link href={`/t/${form.tenant}`}>Open {form.tenant}</Link>, then run cash application on its Receipts page or score customers on Customers.
        </p>
      ) : null}
    </div>
  );
}
