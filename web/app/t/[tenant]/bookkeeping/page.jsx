"use client";

import { useState } from "react";
import Link from "next/link";
import { useParams } from "next/navigation";
import { Target } from "@/lib/api";
import { ErrorNote, Kpi, Loading, useLoad } from "@/components/ui";
import { Act, Can, Empty, Status, Tone, money, words } from "@/components/target";

/** The company's books (TallyPrime or MCSCA) against open invoices (AR) and bills (AP): what each side says is open,
  * the differences to review, and the receipt and payment vouchers waiting to go into the books. Sync only reads the
  * books; vouchers are sent by someone with the books.post permission. */
const KIND = { tally: "TallyPrime", mcs: "MCSCA (MCS Surat)" };
const SIDE = { ar: "Receivables (AR)", ap: "Payables (AP)" };
const PARTY_TONE = { matched: "good", differs: "bad", not_in_books: "warn", only_in_books: "warn" };
const VOUCHER_TONE = { sent: "good", file: "good", failed: "bad" };
const MISMATCH = {
  missing_in_books: "Not in books", missing_in_i2c: "Not open in i2c", amount_differs: "Amount differs",
  settled_in_books: "Settled in books", party_not_in_books: "Party not in books", party_only_in_books: "Party only in books",
};

export default function Bookkeeping() {
  const { tenant } = useParams();
  const d = useLoad(() => Target.bookkeeping(tenant), [tenant]);
  const [pick, setPick] = useState(null);
  if (d.error) return <div className="page"><h1>Bookkeeping</h1><ErrorNote error={d.error} /></div>;
  if (!d.data) return <div className="page"><Loading /></div>;
  const books = d.data.books;
  const b = books.find((x) => x.connector.id === pick) || books[0];
  return (
    <main className="page wide">
      <div className="page-head">
        <div>
          <h1>Bookkeeping</h1>
          <p className="muted">Your books in Tally or MCS compared with the invoices and bills open here. A sync only reads the books.
            Receipts and vendor payments go into the books as vouchers when you send them.</p>
        </div>
      </div>
      {books.length === 0 ? <NoBooks tenant={tenant} /> : <>
        {books.length > 1 && <div className="desk-head" role="group" aria-label="Books">
          <div>{books.map((x) => <button key={x.connector.id} aria-pressed={x === b} onClick={() => setPick(x.connector.id)}>
            {x.connector.id} · {KIND[x.connector.kind]}</button>)}</div>
        </div>}
        <Book key={b.connector.id} tenant={tenant} b={b} ccy={d.data.baseCurrency} modules={d.data.modules} reload={d.reload} />
      </>}
    </main>
  );
}

function NoBooks({ tenant }) {
  return (
    <section className="panel">
      <h2>No books connected</h2>
      <p className="muted">Add a connector of kind <code>tally</code> or <code>mcs</code>. In sandbox mode it reads sample books made from
        your open invoices and bills, so you can try the reconciliation before you connect the real books.</p>
      <Can perm="platform.admin" otherwise={<p className="muted">Ask a platform administrator to add one.</p>}>
        <Link className="button" href={`/t/${tenant}/integrations`}>Add a connector on the Integrations page</Link>
      </Can>
    </section>
  );
}

function Book({ tenant, b, ccy, modules, reload }) {
  const c = b.connector;
  const [tab, setTab] = useState(modules[0] || "review");
  const [preview, setPreview] = useState(null);
  const ready = b.exports.ready;
  const readyIds = b.exports.readyIds || [];
  const tabs = [...modules.map((m) => [m, SIDE[m]]), ["review", `Items to review (${b.mismatchesTotal})`],
    ["vouchers", `Vouchers (${ready + b.exports.blocked})`], ["history", "Sync history"]];
  const last = b.syncs[0];
  return <>
    <section className="panel">
      <div className="page-head">
        <div>
          <h2>{KIND[c.kind]} <span className="muted">· {c.id}</span> <Status value={c.mode} /> {!c.enabled && <Tone tone="bad">switched off</Tone>}</h2>
          <p className="muted">
            {last ? <>Last sync {last.finishedAt} by {last.by}: {last.status === "ok" ? last.detail : <span className="note-inline bad">{last.detail}</span>}</> : "Not synced yet."}
            {c.mode === "sandbox" && b.sandboxDir && <><br />Sample books in <code>{b.sandboxDir}</code>. Replace the files with your own export to reconcile real books.</>}
          </p>
        </div>
        <div className="actions">
          <Can perm="books.sync">
            <Act label="Sync now" kind="primary" disabled={!c.enabled} run={() => Target.syncBooks(tenant, c.id)} after={reload} />
            <Act label="Preview vouchers" disabled={!b.synced} run={() => Target.previewVouchers(tenant, c.id)} after={(r) => setPreview(r)} />
          </Can>
          <Can perm="books.post">
            {/* Send names the vouchers counted here: anything that became pending after the page loaded waits for the next look */}
            <Act label={`Send ${ready} voucher${ready === 1 ? "" : "s"}`} disabled={!b.synced || ready === 0 || !c.enabled || !readyIds.length}
              confirm={`Send ${readyIds.length} voucher(s) to ${KIND[c.kind]}? Each one is sent once; vouchers with problems are held back.`}
              run={() => Target.exportVouchers(tenant, c.id, readyIds)}
              after={(r) => { setPreview(null); setTab("vouchers"); reload(); return r; }} />
          </Can>
        </div>
      </div>
    </section>

    {!b.synced ? <section className="panel"><Empty>Sync to read the ledgers and outstanding bills from the books.</Empty></section> : <>
      <div className="kpis">
        {modules.map((m) => <SideKpis key={m} side={m} s={b.summary[m]} ccy={ccy} />)}
        <Kpi label="Items to review" hint="bills and parties that do not agree">{b.mismatchesTotal}</Kpi>
        <Kpi label="Vouchers ready" hint={b.exports.blocked ? `${b.exports.blocked} held back` : "none held back"}>{ready}</Kpi>
      </div>

      {preview && <section className="panel">
        <div className="page-head"><div><h2>Voucher preview</h2>
          <p className="muted">{preview.ready} ready, {preview.blocked} held back. Nothing was sent.</p></div>
          <div className="actions"><button className="secondary" onClick={() => setPreview(null)}>Close</button></div></div>
        <pre className="letter">{preview.preview || "No vouchers ready."}</pre>
      </section>}

      <section className="desk" aria-label="Reconciliation">
        <div className="desk-head" role="group" aria-label="Sections">
          <div>{tabs.map(([id, label]) => <button key={id} aria-pressed={tab === id} onClick={() => setTab(id)}>{label}</button>)}</div>
        </div>
        {SIDE[tab] ? <Parties rows={b.parties.filter((p) => p.side === tab)} ccy={ccy} side={tab} s={b.summary[tab]} />
          : tab === "review" ? <Review rows={b.mismatches} total={b.mismatchesTotal} ccy={ccy} />
          : tab === "vouchers" ? <Vouchers b={b} ccy={ccy} />
          : <History rows={b.syncs} ccy={ccy} />}
      </section>
    </>}
  </>;
}

function SideKpis({ side, s, ccy }) {
  if (!s) return null;
  const label = side === "ar" ? "Receivables" : "Payables";
  const off = Math.abs(s.difference) > 100;
  return <>
    <Kpi label={`${label} open here`} hint={`${s.parties} ${s.parties === 1 ? "party" : "parties"}${s.skippedForeign ? ` · ${s.skippedForeign} in other currencies not compared` : ""}`}>{money(s.i2cOpen, ccy)}</Kpi>
    <Kpi label={`${label} in books`} hint={`ledger balances · bills ${money(s.booksOpen, ccy)}`}>{money(s.booksBalance, ccy)}</Kpi>
    <Kpi label={`${label} difference`} hint={`${s.partiesMatched} of ${s.parties} parties agree`}>
      <Tone tone={off ? "bad" : "good"}>{money(s.difference, ccy)}</Tone></Kpi>
  </>;
}

function Parties({ rows, ccy, side, s }) {
  const [all, setAll] = useState(false);
  const shown = all ? rows : rows.filter((r) => r.status !== "matched");
  return <>
    <div className="row">
      <label className="check"><input type="checkbox" checked={all} onChange={(e) => setAll(e.target.checked)} /> Show parties that agree too</label>
      {s && <span className="muted">{s.partiesMatched} of {s.parties} {side === "ar" ? "customers" : "vendors"} agree with the books.</span>}
    </div>
    {shown.length === 0 ? <Empty>{rows.length ? "Every party agrees with the books." : "No open items on this side."}</Empty> : (
      <table>
        <thead><tr><th>{side === "ar" ? "Customer" : "Vendor"}</th><th>Ledger in books</th><th>Matched by</th><th className="n">Open here</th>
          <th className="n">Bills in books</th><th className="n">Ledger balance</th><th className="n">Difference</th><th>Status</th></tr></thead>
        <tbody>{shown.map((r) => (
          <tr key={r.side + r.i2cId + r.bookKey}>
            <td>{r.i2cName || <span className="muted">-</span>}{r.i2cId && <div className="muted">{r.i2cId} · {r.i2cBills} open</div>}</td>
            <td>{r.bookName || <span className="muted">-</span>}{r.bookKey && r.bookKey !== r.bookName && <div className="muted">{r.bookKey}</div>}</td>
            <td>{r.matchedBy === "none" ? "-" : words(r.matchedBy)}</td>
            <td className="n">{money(r.i2cOpenCents, ccy)}</td>
            <td className="n">{money(r.booksOpenCents, ccy)}<div className="muted">{r.booksBills} bill(s)</div></td>
            <td className="n">{money(r.booksBalanceCents, ccy)}</td>
            <td className="n">{Math.abs(r.differenceCents) > 100 ? <strong>{money(r.differenceCents, ccy)}</strong> : money(r.differenceCents, ccy)}</td>
            <td><Tone tone={PARTY_TONE[r.status]}>{words(r.status)}</Tone></td>
          </tr>))}</tbody>
      </table>
    )}
  </>;
}

function Review({ rows, total, ccy }) {
  const [kind, setKind] = useState("");
  const kinds = [...new Set(rows.map((r) => r.kind))];
  const shown = kind ? rows.filter((r) => r.kind === kind) : rows;
  if (rows.length === 0) return <Empty>Nothing to review: the books and i2c agree bill by bill.</Empty>;
  return <>
    <div className="row">
      <label>Show <select value={kind} onChange={(e) => setKind(e.target.value)}>
        <option value="">All ({rows.length})</option>
        {kinds.map((k) => <option key={k} value={k}>{MISMATCH[k] || words(k)} ({rows.filter((r) => r.kind === k).length})</option>)}
      </select></label>
      {total > rows.length && <span className="muted">Showing the first {rows.length} of {total}.</span>}
    </div>
    <table>
      <thead><tr><th>Side</th><th>What</th><th>Party</th><th>Reference</th><th className="n">Open here</th><th className="n">Open in books</th><th>Note</th></tr></thead>
      <tbody>{shown.map((r, i) => (
        <tr key={i}>
          <td>{r.side.toUpperCase()}</td>
          <td><Tone tone={r.kind === "amount_differs" || r.kind === "missing_in_books" ? "bad" : "warn"}>{MISMATCH[r.kind] || words(r.kind)}</Tone></td>
          <td>{r.party}</td><td>{r.ref || "-"}</td>
          <td className="n">{r.i2cOpenCents === null ? "-" : money(r.i2cOpenCents, ccy)}</td>
          <td className="n">{r.booksOpenCents === null ? "-" : money(r.booksOpenCents, ccy)}</td>
          <td className="muted">{r.note}</td>
        </tr>))}</tbody>
    </table>
  </>;
}

function VoucherRows({ items, ccy, problems }) {
  return (
    <table>
      <thead><tr><th>Type</th><th>Number</th><th>Date</th><th>Party ledger</th><th className="n">Amount</th><th>{problems ? "Why it is held back" : "Entries"}</th></tr></thead>
      <tbody>{items.map((v) => (
        <tr key={v.side + v.sourceId}>
          <td>{v.type} <span className="muted">{v.side.toUpperCase()}</span></td><td>{v.number}</td><td>{v.date}</td><td>{v.party || "-"}</td>
          <td className="n">{money(v.amountCents, v.currency || ccy)}</td>
          <td>{problems ? <span className="note-inline bad">{v.problems.join("; ")}</span> : (
            <span className="muted">{v.lines.map((l) => `${l.debitCents ? "Dr" : "Cr"} ${l.ledger} ${money(l.debitCents || l.creditCents, v.currency || ccy)}`).join(" · ")}</span>)}</td>
        </tr>))}</tbody>
    </table>
  );
}

function Vouchers({ b, ccy }) {
  const e = b.exports;
  const by = e.byStatus || {};
  return <>
    {e.error && <p className="note-inline bad">Vouchers cannot be exported yet: {e.error}</p>}
    <p className="muted">
      {e.exportFrom && <>From {e.exportFrom} · </>}{e.ready} ready ({money(e.readyCents, ccy)}) · {e.blocked} held back · sent {by.sent?.n || 0} · written to file {by.file?.n || 0} · failed {by.failed?.n || 0}
    </p>
    <h3>Ready to send</h3>
    {e.readyItems.length === 0 ? <Empty>No vouchers waiting.</Empty> : <VoucherRows items={e.readyItems} ccy={ccy} />}
    {e.blockedItems.length > 0 && <><h3>Held back</h3><VoucherRows items={e.blockedItems} ccy={ccy} problems /></>}
    <h3>Sent to the books</h3>
    {b.vouchers.length === 0 ? <Empty>Nothing sent yet.</Empty> : (
      <table>
        <thead><tr><th>When</th><th>Type</th><th>Number</th><th>Party ledger</th><th className="n">Amount</th><th>Status</th><th>Detail</th></tr></thead>
        <tbody>{b.vouchers.map((v) => (
          <tr key={v.side + v.sourceId}>
            <td>{v.at}<div className="muted">{v.by}</div></td><td>{v.type}</td><td>{v.number}</td><td>{v.party}</td>
            <td className="n">{money(v.amountCents, v.currency)}</td>
            <td><Tone tone={VOUCHER_TONE[v.status] || "neutral"}>{v.status === "file" ? "written to file" : words(v.status)}</Tone></td>
            <td className="muted">{v.detail}</td>
          </tr>))}</tbody>
      </table>
    )}
  </>;
}

function History({ rows, ccy }) {
  if (rows.length === 0) return <Empty>No syncs yet.</Empty>;
  return (
    <table>
      <thead><tr><th>Finished</th><th>Mode</th><th>Status</th><th className="n">Parties</th><th className="n">Bills</th><th className="n">AR difference</th>
        <th className="n">AP difference</th><th className="n">To review</th><th>By</th></tr></thead>
      <tbody>{rows.map((r, i) => (
        <tr key={i}>
          <td>{r.finishedAt}</td><td>{r.mode}</td>
          <td>{r.status === "ok" ? <Tone tone="good">ok</Tone> : <><Tone tone="bad">failed</Tone><div className="note-inline bad">{r.detail}</div></>}</td>
          <td className="n">{r.parties}</td><td className="n">{r.bills}</td>
          <td className="n">{money(r.arDifferenceCents, ccy)}</td><td className="n">{money(r.apDifferenceCents, ccy)}</td>
          <td className="n">{r.mismatches}</td><td>{r.by}</td>
        </tr>))}</tbody>
    </table>
  );
}
