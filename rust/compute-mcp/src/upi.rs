//! UPI (NPCI) for receivables.
//! Inbound: merchant credit notifications the sponsor/PSP bank sends (webhook JSON or a daily
//!   settlement file). Every PSP names fields differently, so keys are mapped by a profile.
//! Outbound: the UPI intent link printed as a QR code on each invoice (upi://pay?...), with the
//!   invoice number in `tr` so the credit comes back already matched.
use crate::money::{format_minor, parse_minor};
use crate::txn::BankTxn;
use schemars::JsonSchema;
use serde::{Deserialize, Serialize};
use serde_json::Value;

/// Field map for JSON payment notifications: UPI PSP webhooks and settlement files, and bank API credit alerts
/// (virtual account, NEFT/RTGS/IMPS). Every PSP and bank names fields differently, so keys are mapped by a profile.
/// A key may be a dotted path into nested JSON (`payload.payment.entity.amount`). The defaults match the common
/// NPCI-style UPI callback; profiles for other providers live in EVENT_PROFILES_DIR (config/event-profiles).
#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema)]
pub struct UpiProfile {
    /// Profile id (the file name without .json).
    #[serde(default)] pub id: String,
    #[serde(default = "d_rrn")] pub rrn: String,
    #[serde(default = "d_amount")] pub amount: String,
    #[serde(default = "d_payer_vpa")] pub payer_vpa: String,
    #[serde(default = "d_payer_name")] pub payer_name: String,
    #[serde(default = "d_payee_vpa")] pub payee_vpa: String,
    #[serde(default = "d_note")] pub note: String,
    #[serde(default = "d_tr")] pub txn_ref: String,
    /// Empty: every notification counts as money received.
    #[serde(default = "d_status")] pub status: String,
    #[serde(default = "d_date")] pub date: String,
    /// Status values that mean the money arrived.
    #[serde(default = "d_ok")] pub success_values: Vec<String>,
    /// Where the list of notifications sits, when it is not the document itself (e.g. `data.transactions`).
    #[serde(default)] pub items: Option<String>,
    /// Only notifications whose `filter_field` is one of `filter_values` (e.g. `event` = payment.captured).
    #[serde(default)] pub filter_field: Option<String>,
    #[serde(default)] pub filter_values: Vec<String>,
    /// true when the amount is already in minor units (paise), as some PSPs send it.
    #[serde(default)] pub amount_minor: bool,
    #[serde(default)] pub currency: Option<String>,
    #[serde(default = "d_ccy")] pub default_currency: String,
    /// Field holding the rail (NEFT, RTGS, IMPS, UPI ...); `default_rail` when absent.
    #[serde(default)] pub rail: Option<String>,
    #[serde(default = "d_rail")] pub default_rail: String,
    #[serde(default)] pub payer_account: Option<String>,
    #[serde(default)] pub payer_ifsc: Option<String>,
    #[serde(default)] pub virtual_account: Option<String>,
    /// Bank UTR, when the provider sends one next to its own reference.
    #[serde(default)] pub utr: Option<String>,
    /// Recorded as the transaction's source_format: `upi` or e.g. `bank_api`.
    #[serde(default = "d_kind")] pub source_format: String,
}
fn d_rrn() -> String { "rrn".into() }
fn d_amount() -> String { "amount".into() }
fn d_payer_vpa() -> String { "payerVpa".into() }
fn d_payer_name() -> String { "payerName".into() }
fn d_payee_vpa() -> String { "payeeVpa".into() }
fn d_note() -> String { "txnNote".into() }
fn d_tr() -> String { "txnRef".into() }
fn d_status() -> String { "status".into() }
fn d_date() -> String { "txnDate".into() }
fn d_ok() -> Vec<String> { vec!["SUCCESS".into(), "S".into(), "00".into()] }
fn d_ccy() -> String { "INR".into() }
fn d_rail() -> String { "UPI".into() }
fn d_kind() -> String { "upi".into() }

impl Default for UpiProfile {
    fn default() -> Self { serde_json::from_str("{}").unwrap() }
}

/// The value at a dotted path; numeric parts index arrays (`receivers.0.account_number`).
fn at<'a>(v: &'a Value, k: &str) -> Option<&'a Value> {
    let mut cur = v;
    for part in k.split('.') {
        cur = match (cur, part.parse::<usize>()) {
            (Value::Array(a), Ok(i)) => a.get(i)?,
            _ => cur.get(part)?,
        };
    }
    Some(cur)
}

/// Profiles shipped with the server (rust/compute-mcp/profiles). EVENT_PROFILES_DIR adds more or replaces one by id.
pub fn builtin() -> Vec<UpiProfile> {
    [("bank-api", include_str!("../profiles/bank-api.json")), ("cashfree", include_str!("../profiles/cashfree.json")),
     ("razorpay", include_str!("../profiles/razorpay.json")), ("razorpay-va", include_str!("../profiles/razorpay-va.json"))]
        .into_iter().map(|(id, t)| { let mut p: UpiProfile = serde_json::from_str(t).expect(id); p.id = id.into(); p }).collect()
}

/// A value at a dotted path, as text.
fn s(v: &Value, k: &str) -> Option<String> {
    if k.is_empty() { return None; }
    match at(v, k)? {
        Value::String(x) => Some(x.trim().to_string()).filter(|x| !x.is_empty()),
        Value::Number(n) => Some(n.to_string()),
        _ => None,
    }
}
fn so(v: &Value, k: &Option<String>) -> Option<String> { k.as_deref().and_then(|k| s(v, k)) }

/// The JSON document as a list of notifications: an array, one object, or JSON Lines.
fn documents(content: &str) -> Result<Vec<Value>, String> {
    Ok(match serde_json::from_str::<Value>(content.trim()) {
        Ok(Value::Array(a)) => a,
        Ok(o @ Value::Object(_)) => vec![o],
        _ => content.lines().filter(|l| !l.trim().is_empty())
            .map(|l| serde_json::from_str(l).map_err(|e| format!("json line: {e}"))).collect::<Result<_, _>>()?,
    })
}

fn notifications(content: &str, p: &UpiProfile) -> Result<Vec<Value>, String> {
    let docs = documents(content)?;
    Ok(match &p.items {
        None => docs,
        Some(path) => docs.into_iter().flat_map(|d| {
            match at(&d, path) { Some(Value::Array(a)) => a.clone(), Some(o @ Value::Object(_)) => vec![o.clone()], _ => vec![] }
        }).collect(),
    })
}

/// Does this profile carry money in this payload? True when its reference and amount fields are present in a
/// notification that passes its event filter. Used to pick a profile when the sender did not name one.
pub fn fits(content: &str, p: &UpiProfile) -> bool {
    let Ok(items) = notifications(content, p) else { return false };
    items.iter().filter(|it| passes_filter(it, p))
        .any(|it| (s(it, &p.rrn).is_some() || so(it, &p.utr).is_some()) && s(it, &p.amount).is_some())
}

/// Is this payload from this profile's sender, even if it carries no money (a failed payment, another event type)?
pub fn recognises(content: &str, p: &UpiProfile) -> bool {
    let Ok(items) = notifications(content, p) else { return false };
    match &p.filter_field {
        Some(f) => items.iter().any(|it| s(it, f).is_some() && s(it, &p.amount).is_some()),
        None => false,
    }
}

fn passes_filter(it: &Value, p: &UpiProfile) -> bool {
    match &p.filter_field {
        None => true,
        Some(f) => s(it, f).is_some_and(|v| p.filter_values.iter().any(|ok| ok.eq_ignore_ascii_case(&v))),
    }
}

/// Dates: ISO text (first 10 characters) or Unix seconds.
fn day(v: String) -> String {
    if v.len() >= 9 && v.chars().all(|c| c.is_ascii_digit()) {
        if let Ok(secs) = v.parse::<i64>() {
            let secs = if secs > 100_000_000_000 { secs / 1000 } else { secs };
            if let Some(d) = chrono::DateTime::from_timestamp(secs + 19_800, 0) { // IST, the PSPs' settlement day
                return d.format("%Y-%m-%d").to_string();
            }
        }
    }
    v.chars().take(10).collect()
}

/// Parse payment notifications with a profile. Failed or pending transactions, and events the profile filters out,
/// are skipped. Returns (txns, skipped count).
pub fn parse_notifications(content: &str, p: &UpiProfile) -> Result<(Vec<BankTxn>, usize), String> {
    let items = notifications(content, p)?;
    let mut out = vec![];
    let mut skipped = 0;
    for it in items {
        if !passes_filter(&it, p) {
            skipped += 1;
            continue;
        }
        if !p.status.is_empty() {
            let status = s(&it, &p.status).unwrap_or_default().to_ascii_uppercase();
            if !p.success_values.iter().any(|ok| ok.eq_ignore_ascii_case(&status)) {
                skipped += 1;
                continue;
            }
        }
        let utr = so(&it, &p.utr);
        let rrn = s(&it, &p.rrn).or(utr.clone()).ok_or("notification without a reference (RRN/UTR)")?;
        let ccy = so(&it, &p.currency).map(|c| c.to_ascii_uppercase()).unwrap_or_else(|| p.default_currency.clone());
        let raw_amount = s(&it, &p.amount).ok_or("notification without amount")?;
        let amount = if p.amount_minor { raw_amount.parse::<i64>().map_err(|e| format!("amount in minor units: {e}"))? } else { parse_minor(&raw_amount, crate::money::exponent(&ccy))? };
        let note = s(&it, &p.note).unwrap_or_default();
        let tr = s(&it, &p.txn_ref);
        let rail = so(&it, &p.rail).map(|r| r.to_ascii_uppercase()).unwrap_or_else(|| p.default_rail.clone());
        let mut t = BankTxn {
            bank_ref: rrn.clone(), account: s(&it, &p.payee_vpa).unwrap_or_default(), currency: ccy,
            amount_cents: amount, direction: "CRDT".into(), booking_date: s(&it, &p.date).map(day).unwrap_or_default(),
            value_date: String::new(), rail, utr: Some(utr.unwrap_or(rrn)), end_to_end_id: tr.clone(),
            counterparty_name: s(&it, &p.payer_name), vpa: s(&it, &p.payer_vpa).map(|v| v.to_ascii_lowercase()),
            counterparty_account: so(&it, &p.payer_account), counterparty_bank: so(&it, &p.payer_ifsc).map(|x| x.to_ascii_uppercase()),
            virtual_account: so(&it, &p.virtual_account),
            narrative: [tr.unwrap_or_default(), note].into_iter().filter(|x| !x.is_empty()).collect::<Vec<_>>().join(" "),
            source_format: p.source_format.clone(), ..Default::default()
        };
        if t.rail != "UPI" { crate::narration::enrich(&mut t); }
        out.push(t);
    }
    Ok((out, skipped))
}

fn enc(s: &str) -> String {
    s.bytes().map(|b| match b {
        b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' | b'@' => (b as char).to_string(),
        _ => format!("%{b:02X}"),
    }).collect()
}

/// UPI intent link (NPCI deep-link spec): payee VPA, payee name, amount, INR, note, and the invoice number as `tr`.
pub fn intent_uri(payee_vpa: &str, payee_name: &str, amount_paise: i64, invoice_ref: &str, note: &str) -> Result<String, String> {
    if !crate::narration::is_vpa(payee_vpa) {
        return Err(format!("invalid_vpa: {payee_vpa}"));
    }
    if amount_paise <= 0 {
        return Err("invalid_amount".into());
    }
    Ok(format!("upi://pay?pa={}&pn={}&am={}&cu=INR&tr={}&tn={}",
        enc(payee_vpa), enc(payee_name), format_minor(amount_paise, 2), enc(invoice_ref), enc(note)))
}

/// The intent link as an inline SVG QR code, for invoice templates.
pub fn qr_svg(data: &str) -> Result<String, String> {
    let code = qrcode::QrCode::new(data.as_bytes()).map_err(|e| format!("qr: {e}"))?;
    Ok(code.render::<qrcode::render::svg::Color>().min_dimensions(160, 160).quiet_zone(true).build())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn notifications() {
        let j = r#"[{"rrn":"634912345680","amount":"59000.00","payerVpa":"Shree@OKICICI","payerName":"Shree Traders","payeeVpa":"acmefoods@hdfcbank","txnRef":"INV-IN-1004","status":"SUCCESS","txnDate":"2026-12-15T11:02:00+05:30"},
                    {"rrn":"634912345681","amount":"100.00","status":"FAILURE"}]"#;
        let (t, skipped) = parse_notifications(j, &UpiProfile::default()).unwrap();
        assert_eq!(skipped, 1);
        assert_eq!(t[0].amount_cents, 5_900_000);
        assert_eq!(t[0].vpa.as_deref(), Some("shree@okicici"));
        assert_eq!(t[0].end_to_end_id.as_deref(), Some("INV-IN-1004"));
        assert_eq!(t[0].booking_date, "2026-12-15");
    }
    #[test]
    fn intent() {
        let u = intent_uri("acmefoods@hdfcbank", "Acme Foods Pvt Ltd", 11_800_000, "INV-IN-1001", "Invoice INV-IN-1001").unwrap();
        assert_eq!(u, "upi://pay?pa=acmefoods@hdfcbank&pn=Acme%20Foods%20Pvt%20Ltd&am=118000.00&cu=INR&tr=INV-IN-1001&tn=Invoice%20INV-IN-1001");
        assert!(qr_svg(&u).unwrap().starts_with("<?xml"));
    }

    fn profile(name: &str) -> UpiProfile {
        builtin().into_iter().find(|p| p.id == name).unwrap()
    }
    #[test]
    fn razorpay_upi() {
        let j = r#"{"entity":"event","event":"payment.captured","payload":{"payment":{"entity":{"id":"pay_29QQoUBi66xm2f","amount":5900000,"currency":"INR","status":"captured","method":"upi","vpa":"Shree@okicici","description":"Invoice INV-IN-1004","notes":{"invoice_id":"INV-IN-1004"},"acquirer_data":{"rrn":"634912345690"},"created_at":1797487200}}}}"#;
        let p = profile("razorpay");
        assert!(fits(j, &p));
        assert!(!fits(j, &profile("cashfree")));
        let (t, _) = parse_notifications(j, &p).unwrap();
        assert_eq!(t[0].amount_cents, 5_900_000);
        assert_eq!(t[0].bank_ref, "634912345690");
        assert_eq!(t[0].vpa.as_deref(), Some("shree@okicici"));
        assert_eq!(t[0].end_to_end_id.as_deref(), Some("INV-IN-1004"));
        assert_eq!(t[0].booking_date.len(), 10);
        // other event types are not money received
        let failed = j.replace("payment.captured", "payment.failed");
        assert_eq!(parse_notifications(&failed, &p).unwrap().0.len(), 0);
    }
    #[test]
    fn razorpay_virtual_account() {
        let j = r#"{"event":"virtual_account.credited","payload":{"payment":{"entity":{"amount":11800000,"method":"bank_transfer","created_at":1797487200}},"virtual_account":{"entity":{"receivers":[{"account_number":"2223330099089860"}],"notes":{}}},"bank_transfer":{"entity":{"mode":"NEFT","utr":"HDFCN52026121700000777","amount":11800000,"payer_bank_account":{"name":"Shree Traders","account_number":"50100123456789","ifsc":"hdfc0000123"}}}}}"#;
        let p = profile("razorpay-va");
        assert!(fits(j, &p));
        assert!(!fits(j, &profile("razorpay")) && recognises(j, &profile("razorpay"))); // Razorpay's, but not a UPI payment
        let (t, _) = parse_notifications(j, &p).unwrap();
        assert_eq!(t[0].rail, "NEFT");
        assert_eq!(t[0].virtual_account.as_deref(), Some("2223330099089860"));
        assert_eq!(t[0].counterparty_bank.as_deref(), Some("HDFC0000123"));
        assert_eq!(t[0].amount_cents, 11_800_000);
        assert_eq!(t[0].source_format, "bank_api");
    }
    #[test]
    fn cashfree_and_bank_api() {
        let c = r#"{"data":{"order":{"order_id":"INV-IN-1002"},"payment":{"cf_payment_id":"12376123","payment_status":"SUCCESS","payment_amount":23600.00,"payment_currency":"INR","bank_reference":"634900000111","payment_time":"2026-12-17T11:02:00+05:30","payment_group":"upi","payment_method":{"upi":{"upi_id":"buyer@ybl"}}},"customer_details":{"customer_name":"Mehta Stores"}},"type":"PAYMENT_SUCCESS_WEBHOOK"}"#;
        let (t, _) = parse_notifications(c, &profile("cashfree")).unwrap();
        assert_eq!((t[0].amount_cents, t[0].rail.as_str(), t[0].booking_date.as_str()), (2_360_000, "UPI", "2026-12-17"));
        let b = r#"{"utr":"ICICR52026121700001234","amount":"150000.00","currency":"INR","creditDebitFlag":"C","remitterName":"Kaveri Retail","remitterAccount":"001234567890","remitterIfsc":"ICIC0000001","virtualAccount":"ACMEVA0003","mode":"RTGS","creditDate":"2026-12-17","narration":"RTGS INV-IN-1003"}"#;
        let p = profile("bank-api");
        assert!(fits(b, &p));
        let (t, _) = parse_notifications(b, &p).unwrap();
        assert_eq!((t[0].rail.as_str(), t[0].amount_cents), ("RTGS", 15_000_000));
        assert_eq!(t[0].utr.as_deref(), Some("ICICR52026121700001234"));
        // the default UPI profile does not claim either payload
        assert!(!fits(b, &UpiProfile::default()));
    }
}
