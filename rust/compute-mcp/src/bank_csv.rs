//! Indian bank statement exports (CSV) and bulk-payment upload files.
//!
//! Every Indian bank's net-banking export has its own columns, so parsing is driven by a profile.
//! With no profile, the header row is found and mapped automatically from common column names
//! (Date / Txn Date, Narration / Description / Particulars, Withdrawal / Debit, Deposit / Credit,
//! Chq./Ref.No., Value Dt, Dr/Cr), which covers most exports. A bank with an unusual layout gets a
//! profile file; no code change.
use crate::money::{exponent, format_minor, parse_minor};
use crate::txn::BankTxn;
use chrono::NaiveDate;
use schemars::JsonSchema;
use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Default, Serialize, Deserialize, JsonSchema)]
pub struct CsvProfile {
    pub id: String,
    #[serde(default)] pub bank: String,
    #[serde(default)] pub delimiter: Option<char>,
    #[serde(default)] pub currency: Option<String>,
    #[serde(default)] pub account: Option<String>,
    /// Explicit column names. Any left empty are auto-detected.
    #[serde(default)] pub date_column: Option<String>,
    #[serde(default)] pub value_date_column: Option<String>,
    #[serde(default)] pub narration_column: Option<String>,
    #[serde(default)] pub ref_column: Option<String>,
    #[serde(default)] pub debit_column: Option<String>,
    #[serde(default)] pub credit_column: Option<String>,
    /// Single signed or Dr/Cr-flagged amount column, as some banks export.
    #[serde(default)] pub amount_column: Option<String>,
    #[serde(default)] pub drcr_column: Option<String>,
    /// chrono format, e.g. "%d/%m/%y". Tried before the built-in day-first formats.
    #[serde(default)] pub date_format: Option<String>,
}

const DATE: &[&str] = &["txn date", "transaction date", "tran date", "date", "posting date", "value date"];
const VDATE: &[&str] = &["value dt", "value date"];
const NARR: &[&str] = &["narration", "description", "particulars", "transaction remarks", "remarks", "details", "transaction details"];
const REF: &[&str] = &["chq./ref.no.", "chq/ref no", "ref no./cheque no.", "cheque no", "chq no", "reference no", "ref no", "utr", "utr number", "transaction id"];
const DR: &[&str] = &["withdrawal amt.", "withdrawal amount (inr )", "withdrawal amount", "withdrawals", "withdrawal", "debit amount", "debit", "dr amount", "dr"];
const CR: &[&str] = &["deposit amt.", "deposit amount (inr )", "deposit amount", "deposits", "deposit", "credit amount", "credit", "cr amount", "cr"];
const AMT: &[&str] = &["amount", "transaction amount", "amount (inr)"];
const DRCR: &[&str] = &["dr/cr", "cr/dr", "type", "debit/credit"];

fn norm(s: &str) -> String { s.trim().trim_matches('"').to_ascii_lowercase().split_whitespace().collect::<Vec<_>>().join(" ") }

fn find(headers: &[String], explicit: &Option<String>, names: &[&str], skip: &[usize]) -> Option<usize> {
    if let Some(e) = explicit {
        return headers.iter().position(|h| *h == norm(e));
    }
    for n in names {
        if let Some(i) = headers.iter().enumerate().position(|(i, h)| h == n && !skip.contains(&i)) {
            return Some(i);
        }
    }
    None
}

pub fn parse_date(s: &str, fmt: &Option<String>) -> Option<String> {
    let s = s.trim();
    let mut fmts: Vec<&str> = vec![];
    if let Some(f) = fmt { fmts.push(f); }
    fmts.extend(["%d/%m/%Y", "%d/%m/%y", "%d-%m-%Y", "%d-%m-%y", "%d-%b-%Y", "%d-%b-%y", "%d %b %Y", "%d.%m.%Y", "%Y-%m-%d", "%d %b %y"]);
    let s10: String = s.split_whitespace().take(if s.contains(' ') && s.chars().filter(|c| c.is_alphabetic()).count() > 0 { 3 } else { 1 }).collect::<Vec<_>>().join(" ");
    for f in fmts {
        use chrono::Datelike;
        for cand in [s10.as_str(), s] {
            if let Ok(d) = NaiveDate::parse_from_str(cand, f) {
                if d.year() >= 1970 { return Some(d.format("%Y-%m-%d").to_string()); }
            }
        }
    }
    None
}

/// Parse a bank CSV/TSV export. Rows before the header (bank name, account, period) are skipped;
/// rows after the data (totals, closing balance, disclaimers) are skipped because their date does not parse.
pub fn parse(content: &str, p: &CsvProfile) -> Result<Vec<BankTxn>, String> {
    let delim = p.delimiter.unwrap_or_else(|| {
        let tabs: usize = content.lines().take(30).map(|l| l.matches('\t').count()).sum();
        let commas: usize = content.lines().take(30).map(|l| l.matches(',').count()).sum();
        if tabs > commas { '\t' } else { ',' }
    });
    let mut rdr = csv::ReaderBuilder::new().delimiter(delim as u8).has_headers(false).flexible(true).from_reader(content.as_bytes());
    let rows: Vec<Vec<String>> = rdr.records().filter_map(|r| r.ok()).map(|r| r.iter().map(|c| c.to_string()).collect()).collect();
    let hi = rows.iter().position(|r| {
        let h: Vec<String> = r.iter().map(|c| norm(c)).collect();
        find(&h, &p.date_column, DATE, &[]).is_some() && find(&h, &p.narration_column, NARR, &[]).is_some()
    }).ok_or("no header row with a date and a narration column; add a profile for this bank")?;
    let headers: Vec<String> = rows[hi].iter().map(|c| norm(c)).collect();
    let vd = find(&headers, &p.value_date_column, VDATE, &[]);
    let d = find(&headers, &p.date_column, DATE, &vd.into_iter().collect::<Vec<_>>()).ok_or("no date column")?;
    let n = find(&headers, &p.narration_column, NARR, &[]).ok_or("no narration column")?;
    let r = find(&headers, &p.ref_column, REF, &[]);
    let dr = find(&headers, &p.debit_column, DR, &[]);
    let cr = find(&headers, &p.credit_column, CR, &[]);
    let amt = find(&headers, &p.amount_column, AMT, &[]);
    let drcr = find(&headers, &p.drcr_column, DRCR, &[]);
    if (dr.is_none() || cr.is_none()) && (amt.is_none() || drcr.is_none()) {
        return Err("need debit and credit columns, or an amount column with a Dr/Cr column".into());
    }
    let ccy = p.currency.clone().unwrap_or_else(|| "INR".into());
    let exp = exponent(&ccy);
    let mut out = vec![];
    for row in rows.iter().skip(hi + 1) {
        let cell = |i: Option<usize>| i.and_then(|i| row.get(i)).map(|s| s.trim().to_string()).unwrap_or_default();
        let Some(date) = parse_date(&cell(Some(d)), &p.date_format) else { continue };
        let blank = |s: &str| s.is_empty() || s == "-" || s == "0" || s == "0.00";
        let (dir, amount) = if let (Some(_), Some(_)) = (dr, cr) {
            let (a, b) = (cell(dr), cell(cr));
            if !blank(&b) { ("CRDT", parse_minor(&b, exp)?) } else if !blank(&a) { ("DBIT", parse_minor(&a, exp)?) } else { continue }
        } else {
            let a = cell(amt);
            let f = cell(drcr).to_ascii_uppercase();
            let v = parse_minor(a.trim_start_matches('-'), exp)?;
            (if f.starts_with('C') { "CRDT" } else { "DBIT" }, v)
        };
        let reference = cell(r);
        let mut t = BankTxn {
            bank_ref: String::new(), account: p.account.clone().unwrap_or_default(), currency: ccy.clone(),
            amount_cents: amount.abs(), direction: dir.into(), booking_date: date.clone(),
            value_date: vd.map(|_| parse_date(&cell(vd), &p.date_format).unwrap_or(date.clone())).unwrap_or(date),
            rail: "OTHER".into(), narrative: cell(Some(n)), source_format: format!("csv:{}", if p.id.is_empty() { "auto" } else { &p.id }),
            ..Default::default()
        };
        crate::narration::enrich(&mut t);
        if t.utr.is_none() && reference.len() >= 12 && !reference.chars().all(|c| c == '0') {
            t.utr = Some(reference.clone());
        }
        if t.bank_ref.is_empty() {
            t.bank_ref = t.utr.clone().unwrap_or_else(|| format!("{}-{}-{}", t.booking_date, if reference.is_empty() { "row" } else { &reference }, out.len() + 1));
        }
        out.push(t);
    }
    Ok(out)
}

/// A bulk-upload file for banks without a host-to-host channel. `columns` is the bank's upload
/// layout, one placeholder per column: {rail} {amount} {currency} {debit_account} {name} {account}
/// {ifsc} {vpa} {end_to_end_id} {remarks} {date}. Literal text is kept as is.
#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema)]
pub struct UploadLayout {
    pub columns: Vec<String>,
    #[serde(default)] pub header: Option<Vec<String>>,
    #[serde(default)] pub delimiter: Option<char>,
    /// Rail names this bank uses, e.g. {"NEFT":"N","RTGS":"R","IMPS":"I"}.
    #[serde(default)] pub rail_codes: std::collections::BTreeMap<String, String>,
}

pub fn build_upload(layout: &UploadLayout, b: &crate::iso20022::PaymentBatch) -> Result<String, String> {
    let mut w = csv::WriterBuilder::new().delimiter(layout.delimiter.unwrap_or(',') as u8).from_writer(vec![]);
    if let Some(h) = &layout.header { w.write_record(h).map_err(|e| e.to_string())?; }
    for p in &b.payments {
        if p.currency != "INR" { return Err(format!("{}: bulk upload files are INR only; use pain.001 for {}", p.end_to_end_id, p.currency)); }
        let row: Vec<String> = layout.columns.iter().map(|c| {
            let mut s = c.clone();
            for (k, v) in [
                ("{rail}", layout.rail_codes.get(&p.rail).cloned().unwrap_or(p.rail.clone())),
                ("{amount}", format_minor(p.amount_cents, 2)), ("{currency}", p.currency.clone()),
                ("{debit_account}", b.debtor.account.clone()), ("{name}", p.creditor.name.clone()),
                ("{account}", p.creditor.account.clone()), ("{ifsc}", p.creditor.bank_id.clone()),
                ("{vpa}", p.creditor.vpa.clone().unwrap_or_default()), ("{end_to_end_id}", p.end_to_end_id.clone()),
                ("{remarks}", p.invoice_refs.join(" ")), ("{date}", b.execution_date.clone()),
            ] { s = s.replace(k, &v); }
            s
        }).collect();
        w.write_record(&row).map_err(|e| e.to_string())?;
    }
    String::from_utf8(w.into_inner().map_err(|e| e.to_string())?).map_err(|e| e.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;
    pub const HDFC_LIKE: &str = "ACME FOODS PVT LTD\nAccount No : 50200012345678\n\nDate,Narration,Chq./Ref.No.,Value Dt,Withdrawal Amt.,Deposit Amt.,Closing Balance\n15/12/26,NEFT-HDFCN52026121500000005-KIRANA MART-INV-IN-1005,0000HDFCN520261215,15/12/26,,\"1,18,000.00\",\"11,18,000.00\"\n15/12/26,IMPS/P2A/634912345690/SHREE/ICIC,634912345690,15/12/26,,\"25,000.00\",\"11,43,000.00\"\n16/12/26,CHQ PAID-000123-VENDOR,000123,16/12/26,\"5,000.00\",,\"11,38,000.00\"\n,Closing balance,,,,,\"11,38,000.00\"\n";
    pub const SBI_LIKE: &str = "Txn Date\tValue Date\tDescription\tRef No./Cheque No.\tDebit\tCredit\tBalance\n15 Dec 2026\t15 Dec 2026\tBY TRANSFER-RTGS/SBINR52026121500000077/MEGA RETAIL LLP\tSBINR52026121500000077\t\t500000.00\t1500000.00\n";
    #[test]
    fn auto_maps_hdfc_like() {
        let t = parse(HDFC_LIKE, &CsvProfile::default()).unwrap();
        assert_eq!(t.len(), 3);
        assert_eq!(t[0].amount_cents, 11_800_000);
        assert_eq!(t[0].utr.as_deref(), Some("HDFCN52026121500000005"));
        assert_eq!(t[0].booking_date, "2026-12-15");
        assert_eq!(t[1].rail, "IMPS");
        assert_eq!(t[2].direction, "DBIT");
    }
    #[test]
    fn auto_maps_sbi_like_tsv() {
        let t = parse(SBI_LIKE, &CsvProfile::default()).unwrap();
        assert_eq!(t[0].rail, "RTGS");
        assert_eq!(t[0].amount_cents, 50_000_000);
        assert_eq!(t[0].booking_date, "2026-12-15");
    }
    #[test]
    fn upload_file() {
        let b = crate::iso20022::PaymentBatch {
            message_id: "R1".into(), created_at: "2026-12-17T09:00:00".into(), execution_date: "2026-12-18".into(),
            debtor: crate::iso20022::Party { name: "Acme".into(), account: "502".into(), bank_id: "HDFC0000001".into(), country: "IN".into(), vpa: None },
            payments: vec![crate::iso20022::PaymentInstruction { end_to_end_id: "PAY-1".into(), amount_cents: 1_000_000, currency: "INR".into(),
                creditor: crate::iso20022::Party { name: "Vendor, Ltd".into(), account: "111".into(), bank_id: "ICIC0000456".into(), country: "IN".into(), vpa: None },
                rail: "NEFT".into(), invoice_refs: vec!["VB-1".into()], charge_bearer: None }],
        };
        let l = UploadLayout { columns: vec!["{rail}".into(), "{amount}".into(), "{debit_account}".into(), "{name}".into(), "{account}".into(), "{ifsc}".into(), "{end_to_end_id}".into()],
            header: None, delimiter: None, rail_codes: [("NEFT".to_string(), "N".to_string())].into() };
        assert_eq!(build_upload(&l, &b).unwrap(), "N,10000.00,502,\"Vendor, Ltd\",111,ICIC0000456,PAY-1\n");
    }
}
