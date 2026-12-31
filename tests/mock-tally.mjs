// A stand-in for TallyPrime's XML server (port 9000) for tests/bookkeeping.sh. It answers the three collection
// exports the connector sends (groups, ledgers, bills) and imports vouchers the way Tally does: every ledger must
// exist, debits and credits must agree, REMOTEID makes a second import an alteration, and bill allocations settle the
// bills they name. GET /__vouchers shows what was imported. No dependencies: node tests/mock-tally.mjs <port>
import http from "node:http";

const port = Number(process.argv[2] || 9000);
const groups = [["Sundry Debtors", "Current Assets"], ["Mumbai Debtors", "Sundry Debtors"], ["Sundry Creditors", "Current Liabilities"],
  ["Bank Accounts", "Current Assets"], ["Duties & Taxes", "Current Liabilities"], ["Indirect Expenses", ""]];
// [name, group, gstin]; balances are computed from the bills (debit negative, as Tally exports them)
const ledgers = [["Kirana King Private Limited", "Mumbai Debtors", "27AAACK1234A1Z5"], ["Raj Stores", "Sundry Debtors", ""], ["Old Party", "Sundry Debtors", ""],
  ["Steel Supply Co", "Sundry Creditors", ""], ["Office Mart", "Sundry Creditors", ""], ["HDFC Bank", "Bank Accounts", ""],
  ["TDS Receivable", "Duties & Taxes", ""], ["TDS Payable", "Duties & Taxes", ""], ["Discount Allowed", "Indirect Expenses", ""], ["Bank Charges", "Indirect Expenses", ""]];
// [bill, party ledger, date, closing in paise with Tally's sign]
const bills = [["INV-101", "Kirana King Private Limited", "20261201", -10000000], ["INV-102", "Kirana King Private Limited", "20261205", -5000000],
  ["INV-105", "Kirana King Private Limited", "20261210", -3000000], ["INV-103", "Raj Stores", "20261202", -2000000], ["OP-1", "Old Party", "20250401", -150000],
  ["SS/77", "Steel Supply Co", "20261203", 8000000], ["OM-9", "Office Mart", "20261204", 1000000]];
const extra = { "Old Party": 0 };
const imported = new Map();

const esc = (s) => s.replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;");
const unesc = (s) => s.replace(/&lt;/g, "<").replace(/&gt;/g, ">").replace(/&quot;/g, '"').replace(/&apos;/g, "'").replace(/&amp;/g, "&");
const rs = (p) => (p / 100).toFixed(2);
const tag = (x, t) => (x.match(new RegExp(`<${t}>([\\s\\S]*?)</${t}>`)) || [])[1];
const all = (x, t) => [...x.matchAll(new RegExp(`<${t}>([\\s\\S]*?)</${t}>`, "g"))].map((m) => m[1]);
const envelope = (rows) => `<ENVELOPE><HEADER><VERSION>1</VERSION><STATUS>1</STATUS></HEADER><BODY><DESC></DESC><DATA><COLLECTION>\n${rows.join("\n")}\n</COLLECTION></DATA></BODY></ENVELOPE>`;
const balance = (l) => bills.filter((b) => b[1] === l).reduce((n, b) => n + b[3], 0) + (extra[l] || 0);

function exportCollection(id) {
  if (id === "I2CGroups") return envelope(groups.map(([n, p]) => `<GROUP NAME="${esc(n)}" RESERVEDNAME=""><PARENT TYPE="String">${esc(p)}</PARENT></GROUP>`));
  if (id === "I2CLedgers") return envelope(ledgers.map(([n, g, gst]) =>
    `<LEDGER NAME="${esc(n)}" RESERVEDNAME=""><PARENT TYPE="String">${esc(g)}</PARENT><CLOSINGBALANCE TYPE="Amount">${rs(balance(n))}</CLOSINGBALANCE>` +
    (gst ? `<PARTYGSTIN TYPE="String">${gst}</PARTYGSTIN>` : "") + `</LEDGER>`));
  if (id === "I2CBills") return envelope(bills.map(([n, p, d, c]) =>
    `<BILL NAME="${esc(n)}"><PARENT TYPE="String">${esc(p)}</PARENT><BILLDATE TYPE="Date">${d}</BILLDATE><CLOSINGBALANCE TYPE="Amount">${rs(c)}</CLOSINGBALANCE></BILL>`));
  return null;
}

function importVouchers(xml) {
  let created = 0, altered = 0, errors = 0; const lineErrors = [];
  for (const m of xml.matchAll(/<VOUCHER ([^>]*)>([\s\S]*?)<\/VOUCHER>/g)) {
    const remote = (m[1].match(/REMOTEID="([^"]*)"/) || [])[1];
    const body = m[2];
    const entries = all(body, "ALLLEDGERENTRIES.LIST").map((e) => ({
      ledger: unesc(tag(e, "LEDGERNAME")), amount: Math.round(Number(tag(e, "AMOUNT")) * 100), deemed: tag(e, "ISDEEMEDPOSITIVE"),
      bills: all(e, "BILLALLOCATIONS.LIST").map((b) => ({ name: unesc(tag(b, "NAME")), type: tag(b, "BILLTYPE"), amount: Math.round(Number(tag(b, "AMOUNT")) * 100) })),
    }));
    const missing = entries.find((e) => !ledgers.some((l) => l[0] === e.ledger));
    if (missing) { errors++; lineErrors.push(`Ledger '${missing.ledger}' does not exist!`); continue; }
    if (entries.reduce((n, e) => n + e.amount, 0) !== 0) { errors++; lineErrors.push("Voucher totals do not match!"); continue; }
    if (entries.some((e) => (e.amount < 0) !== (e.deemed === "Yes"))) { errors++; lineErrors.push("ISDEEMEDPOSITIVE does not agree with the amount sign"); continue; }
    if (imported.has(remote)) { altered++; continue; } // REMOTEID: the same voucher again is an alteration, not a duplicate
    imported.set(remote, { type: (m[1].match(/VCHTYPE="([^"]*)"/) || [])[1], date: tag(body, "DATE"), number: unesc(tag(body, "VOUCHERNUMBER") || ""), entries });
    for (const e of entries) for (const b of e.bills) {
      const bill = bills.find((x) => x[0] === b.name && x[1] === e.ledger);
      if (bill) bill[3] += b.amount; else extra[e.ledger] = (extra[e.ledger] || 0) + b.amount;
    }
    created++;
  }
  return `<RESPONSE><CREATED>${created}</CREATED><ALTERED>${altered}</ALTERED><DELETED>0</DELETED><LASTVCHID>0</LASTVCHID><LASTMID>0</LASTMID>` +
    `<COMBINED>0</COMBINED><IGNORED>0</IGNORED><ERRORS>${errors}</ERRORS><CANCELLED>0</CANCELLED>${lineErrors.map((l) => `<LINEERROR>${esc(l)}</LINEERROR>`).join("")}</RESPONSE>`;
}

http.createServer((req, res) => {
  if (req.method === "GET" && req.url === "/__vouchers") {
    res.writeHead(200, { "Content-Type": "application/json" });
    return res.end(JSON.stringify([...imported].map(([id, v]) => ({ id, ...v }))));
  }
  let body = "";
  req.setEncoding("utf8");
  req.on("data", (c) => (body += c));
  req.on("end", () => {
    let out;
    if (/<TALLYREQUEST>Import Data<\/TALLYREQUEST>/.test(body)) out = importVouchers(body);
    else if (/<TALLYREQUEST>Export<\/TALLYREQUEST>/.test(body)) out = exportCollection(tag(body, "ID"));
    if (!out) { res.writeHead(400); return res.end("<RESPONSE>Unknown Request</RESPONSE>"); }
    if (tag(body, "ID") === "I2CLedgers") { // Tally answers in UTF-16 when the client asks for it; exercise that path
      res.writeHead(200, { "Content-Type": "text/xml; charset=utf-16" });
      return res.end(Buffer.concat([Buffer.from([0xff, 0xfe]), Buffer.from(out, "utf16le")]));
    }
    res.writeHead(200, { "Content-Type": "text/xml; charset=utf-8" });
    res.end(out);
  });
}).listen(port, "127.0.0.1", () => console.log(`mock Tally on ${port}`));
