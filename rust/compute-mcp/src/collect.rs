//! Payment requests (collect): every way a customer can pay one invoice, and the processors' events about it.
//!
//! `build_payment_request` turns the routes that are open for this payer (see routing.rs) and the tenant's own
//! accounts into concrete instructions: a UPI intent link and QR code, a virtual account, bank transfer details for
//! the right rail (NEFT/RTGS, ACH/wire, SEPA, SWIFT, rupee vostro), and processor checkout for cards and local
//! collection. Every mode quotes the request id and invoice number so the money comes back already matched.
//!
//! `parse_processor_event` reads a processor webhook (Razorpay, Stripe, Cashfree, PayU, Adyen, PayPal, or your own
//! profile) into normalized events: captured, failed, refunded, settled. Field paths live in processor profiles,
//! so a new processor is a JSON file, not code. `sample_processor_event` writes a payload in the same shape, for tests
//! and the demo simulator.
use crate::money::{exponent, format_minor, parse_minor};
use crate::routing::RouteResult;
use schemars::JsonSchema;
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value};
use std::collections::BTreeMap;

pub const BUILTIN_PROFILES: &[&str] = &[
    include_str!("../processors/razorpay.json"),
    include_str!("../processors/stripe.json"),
    include_str!("../processors/cashfree.json"),
    include_str!("../processors/payu.json"),
    include_str!("../processors/adyen.json"),
    include_str!("../processors/paypal.json"),
];

// ---------- processor profiles and events ----------

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema)]
pub struct EventKind {
    pub events: Vec<String>,
    /// Normalized field -> dotted path in the payload. Alternatives separated by |. Fields: id, payment_id, amount,
    /// currency, request_ref, method, utr, fee, tax, error, payment_ids.
    pub fields: BTreeMap<String, String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema)]
pub struct ProcessorProfile {
    pub id: String,
    pub name: String,
    /// How the processor signs its webhooks: razorpay | stripe | cashfree | i2c
    #[serde(default = "d_sig")] pub signature: String,
    pub event_field: String,
    #[serde(default)] pub amount_minor: bool,
    #[serde(default = "d_ccy")] pub default_currency: String,
    /// For batched webhooks (Adyen): where the list sits, and the key wrapping each item.
    #[serde(default)] pub items: Option<String>,
    #[serde(default)] pub item_prefix: Option<String>,
    /// A boolean-ish field that, when "false", turns the event into a failure (Adyen `success`).
    #[serde(default)] pub success_field: Option<String>,
    /// captured | failed | refunded | settled
    pub kinds: BTreeMap<String, EventKind>,
}
fn d_sig() -> String { "i2c".into() }
fn d_ccy() -> String { "INR".into() }

pub fn builtin_profiles() -> Vec<ProcessorProfile> {
    BUILTIN_PROFILES.iter().map(|s| serde_json::from_str(s).expect("built-in processor profile parses")).collect()
}

/// Built-in profiles, then `*.json` from `dir` (same id replaces the built-in one).
pub fn load_profiles(dir: Option<&std::path::Path>) -> Vec<ProcessorProfile> {
    let mut out = builtin_profiles();
    if let Some(d) = dir {
        if let Ok(rd) = std::fs::read_dir(d) {
            for p in rd.flatten().map(|e| e.path()).filter(|p| p.extension().is_some_and(|x| x == "json")) {
                if let Some(pr) = std::fs::read_to_string(&p).ok().and_then(|t| serde_json::from_str::<ProcessorProfile>(&t).ok()) {
                    out.retain(|x| x.id != pr.id);
                    out.push(pr);
                }
            }
        }
    }
    out
}

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema, PartialEq)]
pub struct ProcessorEvent {
    pub processor: String,
    /// The processor's own event name (payment.captured, payout.paid ...).
    pub event: String,
    /// captured | failed | refunded | settled
    pub kind: String,
    /// The processor's id for the payment, refund or settlement.
    pub id: String,
    /// For refunds: the payment refunded.
    pub payment_id: Option<String>,
    /// Our payment request id, when the processor echoes it back (notes, metadata, reference).
    pub request_ref: Option<String>,
    pub amount_cents: i64,
    pub currency: String,
    pub method: Option<String>,
    /// Bank reference: RRN/UTR for a payment, the payout UTR for a settlement.
    pub utr: Option<String>,
    pub fee_cents: i64,
    pub tax_cents: i64,
    pub error: Option<String>,
    /// For settlements: the payments it pays out, when the processor lists them.
    pub payment_ids: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema)]
pub struct ParsedEvents {
    pub processor: String,
    pub events: Vec<ProcessorEvent>,
    /// Events in the payload that are not one of the four kinds (e.g. order.paid next to payment.captured).
    pub ignored: Vec<String>,
}

fn at<'a>(v: &'a Value, path: &str) -> Option<&'a Value> {
    let mut cur = v;
    for part in path.split('.') {
        cur = match (cur, part.parse::<usize>()) {
            (Value::Array(a), Ok(i)) => a.get(i)?,
            _ => cur.get(part)?,
        };
    }
    if cur.is_null() { None } else { Some(cur) }
}
fn first<'a>(v: &'a Value, paths: Option<&String>) -> Option<&'a Value> {
    paths?.split('|').find_map(|p| at(v, p.trim()))
}
fn as_text(v: &Value) -> String {
    match v { Value::String(s) => s.clone(), other => other.to_string() }
}
fn money(v: Option<&Value>, minor: bool, ccy: &str) -> Result<i64, String> {
    match v {
        None => Ok(0),
        Some(Value::Number(n)) if minor => n.as_i64().ok_or_else(|| format!("amount {n} is not whole minor units")),
        Some(Value::Number(n)) => parse_minor(&n.to_string(), exponent(ccy)),
        Some(Value::String(s)) if minor => s.trim().parse::<i64>().map_err(|_| format!("amount {s} is not whole minor units")),
        Some(Value::String(s)) => parse_minor(s, exponent(ccy)),
        Some(o) => Err(format!("amount {o} is not a number")),
    }
}

pub fn parse_events(profile: &ProcessorProfile, text: &str) -> Result<ParsedEvents, String> {
    let doc: Value = serde_json::from_str(text).map_err(|e| format!("not_json: {e}"))?;
    let items: Vec<&Value> = match &profile.items {
        Some(p) => at(&doc, p).and_then(|v| v.as_array()).ok_or_else(|| format!("no {p} list in the payload"))?
            .iter().map(|i| profile.item_prefix.as_ref().and_then(|k| i.get(k)).unwrap_or(i)).collect(),
        None => vec![&doc],
    };
    let mut events = vec![];
    let mut ignored = vec![];
    for item in items {
        let name = at(item, &profile.event_field).map(as_text).ok_or_else(|| format!("no {} field in the payload", profile.event_field))?;
        let found = profile.kinds.iter().find(|(_, k)| k.events.iter().any(|e| e == &name));
        let Some((kind, spec)) = found else { ignored.push(name); continue; };
        let mut kind = kind.clone();
        if let Some(sf) = &profile.success_field {
            if at(item, sf).map(as_text).is_some_and(|s| s.eq_ignore_ascii_case("false")) && kind == "captured" { kind = "failed".into(); }
        }
        let f = |k: &str| first(item, spec.fields.get(k));
        let ccy = f("currency").map(as_text).unwrap_or(profile.default_currency.clone()).to_uppercase();
        let id = f("id").map(as_text).ok_or_else(|| format!("{name}: no id"))?;
        let payment_ids = match f("payment_ids") {
            Some(Value::Array(a)) => a.iter().map(as_text).collect(),
            Some(Value::String(s)) => s.split(',').map(|x| x.trim().to_string()).filter(|x| !x.is_empty()).collect(),
            _ => vec![],
        };
        events.push(ProcessorEvent {
            processor: profile.id.clone(), event: name.clone(), kind, id,
            payment_id: f("payment_id").map(as_text),
            request_ref: f("request_ref").map(as_text).filter(|s| !s.is_empty()),
            amount_cents: money(f("amount"), profile.amount_minor, &ccy).map_err(|e| format!("{name}: {e}"))?,
            currency: ccy.clone(),
            method: f("method").map(as_text),
            utr: f("utr").map(as_text).filter(|s| !s.is_empty()),
            fee_cents: money(f("fee"), profile.amount_minor, &ccy).map_err(|e| format!("{name}: fee {e}"))?,
            tax_cents: money(f("tax"), profile.amount_minor, &ccy).map_err(|e| format!("{name}: tax {e}"))?,
            error: f("error").map(as_text),
            payment_ids,
        });
    }
    Ok(ParsedEvents { processor: profile.id.clone(), events, ignored })
}

fn set_at(root: &mut Value, path: &str, v: Value) {
    let parts: Vec<&str> = path.split('.').collect();
    let mut cur = root;
    for (i, p) in parts.iter().enumerate() {
        let last = i == parts.len() - 1;
        if let Ok(idx) = p.parse::<usize>() {
            if !cur.is_array() { *cur = Value::Array(vec![]); }
            let a = cur.as_array_mut().unwrap();
            while a.len() <= idx { a.push(Value::Null); }
            if last { a[idx] = v; return; }
            if a[idx].is_null() { a[idx] = Value::Object(Map::new()); }
            cur = &mut a[idx];
        } else {
            if !cur.is_object() { *cur = Value::Object(Map::new()); }
            let o = cur.as_object_mut().unwrap();
            if last { o.insert(p.to_string(), v); return; }
            cur = o.entry(p.to_string()).or_insert(Value::Object(Map::new()));
        }
    }
}

/// A webhook body in the processor's own shape, built from its profile: what `parse_events` reads back.
pub fn sample_event(profile: &ProcessorProfile, e: &ProcessorEvent) -> Result<String, String> {
    let spec = profile.kinds.get(&e.kind).ok_or_else(|| format!("{} has no {} events", profile.id, e.kind))?;
    let mut item = Value::Object(Map::new());
    set_at(&mut item, &profile.event_field, Value::String(spec.events[0].clone()));
    let amt = |c: i64| if profile.amount_minor { Value::from(c) } else { Value::String(format_minor(c, exponent(&e.currency))) };
    let p = |k: &str| spec.fields.get(k).map(|s| s.split('|').next().unwrap().trim().to_string());
    let ccy = if profile.id == "stripe" { e.currency.to_lowercase() } else { e.currency.clone() };
    let mut put = |k: &str, v: Value| if let Some(path) = p(k) { set_at(&mut item, &path, v) };
    put("id", Value::String(e.id.clone()));
    put("amount", amt(e.amount_cents));
    put("currency", Value::String(ccy));
    if let Some(r) = &e.request_ref { put("request_ref", Value::String(r.clone())); }
    if let Some(x) = &e.payment_id { put("payment_id", Value::String(x.clone())); }
    if let Some(x) = &e.method { put("method", Value::String(x.clone())); }
    if let Some(x) = &e.utr { put("utr", Value::String(x.clone())); }
    if let Some(x) = &e.error { put("error", Value::String(x.clone())); }
    if e.fee_cents != 0 { put("fee", amt(e.fee_cents)); }
    if e.tax_cents != 0 { put("tax", amt(e.tax_cents)); }
    if !e.payment_ids.is_empty() { put("payment_ids", Value::Array(e.payment_ids.iter().map(|x| Value::String(x.clone())).collect())); }
    if let Some(sf) = &profile.success_field { set_at(&mut item, sf, Value::String("true".into())); }
    let doc = match (&profile.items, &profile.item_prefix) {
        (Some(list), Some(prefix)) => { let mut d = Value::Object(Map::new()); let mut w = Map::new(); w.insert(prefix.clone(), item);
            set_at(&mut d, list, Value::Array(vec![Value::Object(w)])); d }
        (Some(list), None) => { let mut d = Value::Object(Map::new()); set_at(&mut d, list, Value::Array(vec![item])); d }
        _ => item,
    };
    serde_json::to_string(&doc).map_err(|e| e.to_string())
}

// ---------- building a payment request ----------

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema)]
pub struct PayeeAccount {
    pub bank_name: String,
    /// Account number or IBAN.
    pub account_no: String,
    /// IFSC (India), BIC, or a US routing number.
    pub bank_id: String,
    pub currency: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema)]
pub struct RequestInput {
    pub request_id: String,
    pub invoice_id: String,
    pub currency: String,
    pub amount_cents: i64,
    pub payee_name: String,
    pub payee_country: String,
    #[serde(default)] pub payee_vpa: Option<String>,
    pub payer_name: String,
    pub payer_country: String,
    /// The tenant's accounts that can receive this currency.
    #[serde(default)] pub accounts: Vec<PayeeAccount>,
    /// The payer's own virtual account number and its IFSC, when the tenant has a VA scheme.
    #[serde(default)] pub virtual_account: Option<PayeeAccount>,
    /// Processors the tenant is connected to (ids), for card and local-collection checkout.
    #[serde(default)] pub processors: Vec<String>,
    /// Hosted checkout base, e.g. http://localhost:3000/pay/<tenant>/<token>
    pub pay_url: String,
    /// The answer of route_options for this payer and currency.
    pub route: RouteResult,
    /// Limit the request to these modes (UPI, VA, BANK_TRANSFER, SWIFT, SEPA, SRVA, CARD, LOCAL_COLLECTION). Empty = all open ones.
    #[serde(default)] pub modes: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema, PartialEq)]
pub struct Instruction { pub label: String, pub value: String }

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema, PartialEq)]
pub struct PayMode {
    /// UPI | VA | BANK_TRANSFER | SEPA | SWIFT | SRVA | CARD | LOCAL_COLLECTION
    pub mode: String,
    pub title: String,
    /// The rails behind it (UPI, NEFT, RTGS, ACH, SWIFT ...).
    pub rails: Vec<String>,
    /// available | needs_review | needs_license (only modes that may be offered are returned)
    pub status: String,
    pub settlement: String,
    pub instructions: Vec<Instruction>,
    pub link: Option<String>,
    pub qr_svg: Option<String>,
    pub processor: Option<String>,
    pub notes: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema)]
pub struct BuiltRequest {
    pub request_id: String,
    /// What the payer quotes so the money matches itself.
    pub reference: String,
    pub modes: Vec<PayMode>,
    /// Modes that are not offered, and why.
    pub withheld: Vec<Instruction>,
    pub verdict: String,
    pub summary: String,
}

fn offerable(s: &str) -> bool { matches!(s, "available" | "needs_review" | "needs_license") }

pub fn build_request(req: &RequestInput, profiles: &[ProcessorProfile]) -> Result<BuiltRequest, String> {
    if req.amount_cents <= 0 { return Err("invalid_amount".into()); }
    let reference = format!("{} {}", req.invoice_id, req.request_id);
    let route = &req.route;
    let mut modes: Vec<PayMode> = vec![];
    let mut withheld: Vec<Instruction> = vec![];
    let want = |m: &str| req.modes.is_empty() || req.modes.iter().any(|x| x.eq_ignore_ascii_case(m));
    let status_of = |rail: &str| route.routes.iter().find(|r| r.rail == rail).map(|r| r.status.clone());
    let reasons_of = |rail: &str| route.routes.iter().find(|r| r.rail == rail).map(|r| r.reasons.clone()).unwrap_or_default();
    let amount = format_minor(req.amount_cents, exponent(&req.currency));
    if route.verdict == "prohibited" {
        return Ok(BuiltRequest { request_id: req.request_id.clone(), reference, modes: vec![],
            withheld: vec![Instruction { label: "all modes".into(), value: route.summary.clone() }], verdict: route.verdict.clone(), summary: route.summary.clone() });
    }
    let acct = |ccy: &str| req.accounts.iter().find(|a| a.currency == ccy);
    // When the payment as a whole is clear, a mode that still needs a review is held back rather than shown to the
    // customer; when the whole request waits for compliance, its modes are shown once compliance clears it.
    let clear = route.verdict == "available";
    let offer = |m: PayMode, modes: &mut Vec<PayMode>, withheld: &mut Vec<Instruction>| {
        if !want(&m.mode) { return; }
        if m.status == "available" || (!clear && offerable(&m.status)) { modes.push(m) }
        else if offerable(&m.status) { withheld.push(Instruction { label: m.title, value: format!("needs a compliance review first: {}", m.notes.join(" ")) }) }
        else { withheld.push(Instruction { label: m.title, value: m.notes.join(" ") }) }
    };

    // UPI (India, INR): intent link and QR with the invoice number in tr.
    if let Some(st) = status_of("UPI") {
        match &req.payee_vpa {
            Some(vpa) => {
                let mut notes = reasons_of("UPI");
                let (link, qr) = if offerable(&st) {
                    let l = crate::upi::intent_uri(vpa, &req.payee_name, req.amount_cents, &req.invoice_id, &format!("{} {}", req.invoice_id, req.request_id))?;
                    let q = crate::upi::qr_svg(&l)?;
                    (Some(l), Some(q))
                } else { (None, None) };
                if !offerable(&st) { notes.insert(0, format!("not offered: {st}")); }
                offer(PayMode { mode: "UPI".into(), title: "UPI (any UPI app: scan or tap)".into(), rails: vec!["UPI".into()], status: st, settlement: "instant, 24x7".into(),
                    instructions: vec![Instruction { label: "UPI ID".into(), value: vpa.clone() }, Instruction { label: "Amount".into(), value: format!("{amount} INR") }],
                    link, qr_svg: qr, processor: None, notes }, &mut modes, &mut withheld);
            }
            None => withheld.push(Instruction { label: "UPI".into(), value: "the company has no UPI ID on file".into() }),
        }
    }

    // Virtual account (India): the account number identifies the payer.
    if let (Some(va), Some(st)) = (&req.virtual_account, status_of("VA")) {
        let rails: Vec<String> = ["NEFT", "RTGS", "IMPS"].iter().filter(|r| status_of(r).is_some_and(|s| offerable(&s))).map(|s| s.to_string()).collect();
        offer(PayMode { mode: "VA".into(), title: "Bank transfer to your own account number (NEFT / RTGS / IMPS)".into(), rails, status: st, settlement: "IMPS instant, NEFT half-hourly, RTGS real time".into(),
            instructions: vec![Instruction { label: "Beneficiary".into(), value: req.payee_name.clone() },
                               Instruction { label: "Account number".into(), value: va.account_no.clone() },
                               Instruction { label: "IFSC".into(), value: va.bank_id.clone() },
                               Instruction { label: "Amount".into(), value: format!("{amount} {}", req.currency) }],
            link: None, qr_svg: None, processor: None, notes: vec!["This account number is yours alone, so no remittance advice is needed.".into()] }, &mut modes, &mut withheld);
    }

    // Domestic bank transfer on the payee's rails.
    let domestic: Vec<&crate::routing::RouteOption> = route.routes.iter().filter(|r| r.kind == "domestic" && !matches!(r.rail.as_str(), "UPI" | "VA")).collect();
    if !domestic.is_empty() {
        let open: Vec<String> = domestic.iter().filter(|r| offerable(&r.status)).map(|r| r.rail.clone()).collect();
        let st = if open.is_empty() { domestic[0].status.clone() } else { domestic.iter().filter(|r| offerable(&r.status)).map(|r| r.status.clone()).min_by_key(|s| sev(s)).unwrap() };
        match acct(&req.currency) {
            Some(a) => {
                let id_label = if req.payee_country == "IN" { "IFSC" } else if req.payee_country == "US" { "Routing number" } else { "Bank code" };
                offer(PayMode { mode: "BANK_TRANSFER".into(), title: format!("Bank transfer ({})", open.join(" / ")), rails: open.clone(), status: st,
                    settlement: domestic.iter().filter(|r| offerable(&r.status)).map(|r| format!("{}: {}", r.rail, r.settlement)).collect::<Vec<_>>().join("; "),
                    instructions: vec![Instruction { label: "Beneficiary".into(), value: req.payee_name.clone() },
                        Instruction { label: "Bank".into(), value: a.bank_name.clone() }, Instruction { label: "Account".into(), value: a.account_no.clone() },
                        Instruction { label: id_label.into(), value: a.bank_id.clone() }, Instruction { label: "Amount".into(), value: format!("{amount} {}", req.currency) },
                        Instruction { label: "Reference".into(), value: reference.clone() }],
                    link: None, qr_svg: None, processor: None, notes: domestic.iter().filter(|r| !offerable(&r.status)).map(|r| format!("{}: {}", r.rail, r.reasons.join("; "))).collect() },
                    &mut modes, &mut withheld);
            }
            None => withheld.push(Instruction { label: "Bank transfer".into(), value: format!("no {} account to receive into", req.currency) }),
        }
    }

    // SEPA, SWIFT, rupee vostro: to the tenant's account in that currency.
    for (rail, mode, title) in [("SEPA_INST", "SEPA", "SEPA transfer (Instant or standard)"), ("SWIFT", "SWIFT", "International wire (SWIFT)"),
                                ("SRVA", "SRVA", "Rupee payment through a Special Rupee Vostro Account"), ("CIPS", "CIPS", "RMB payment through CIPS")] {
        let Some(st) = status_of(rail) else { continue };
        let mut notes = reasons_of(rail);
        let a = acct(&req.currency);
        if a.is_none() { withheld.push(Instruction { label: title.into(), value: format!("no {} account to receive into", req.currency) }); continue; }
        let a = a.unwrap();
        if !offerable(&st) { notes.insert(0, format!("not offered: {st}")); }
        let mut ins = vec![Instruction { label: "Beneficiary".into(), value: req.payee_name.clone() },
            Instruction { label: "Bank".into(), value: a.bank_name.clone() },
            Instruction { label: if mode == "SEPA" { "IBAN".into() } else { "Account / IBAN".into() }, value: a.account_no.clone() },
            Instruction { label: if req.payee_country == "IN" && mode == "SRVA" { "IFSC".into() } else { "BIC / SWIFT".into() }, value: a.bank_id.clone() },
            Instruction { label: "Amount".into(), value: format!("{amount} {}", req.currency) },
            Instruction { label: "Reference (remittance information)".into(), value: reference.clone() }];
        if mode == "SWIFT" { ins.push(Instruction { label: "Charges".into(), value: "OUR (you pay all fees) so the full amount arrives".into() }); }
        if req.payee_country == "IN" && mode != "SEPA" { ins.push(Instruction { label: "Purpose code".into(), value: "P0102 (exports of goods) or the code for your service".into() }); }
        let settlement = route.routes.iter().find(|r| r.rail == rail).map(|r| r.settlement.clone()).unwrap_or_default();
        offer(PayMode { mode: mode.into(), title: title.into(), rails: vec![rail.into()], status: st, settlement, instructions: ins, link: None, qr_svg: None, processor: None, notes },
            &mut modes, &mut withheld);
    }

    // Processors: card checkout and local collection, one mode per connected processor that can take it.
    for (rail, mode) in [("CARD", "CARD"), ("LOCAL_COLLECTION", "LOCAL_COLLECTION")] {
        let Some(r) = route.routes.iter().find(|r| r.rail == rail) else { continue };
        if !offerable(&r.status) { if want(mode) { withheld.push(Instruction { label: r.name.clone(), value: r.reasons.join("; ") }); } continue; }
        let connected: Vec<&ProcessorProfile> = profiles.iter()
            .filter(|p| req.processors.iter().any(|x| x == &p.id) && r.processors.iter().any(|n| n == &p.name)).collect();
        if connected.is_empty() {
            if want(mode) { withheld.push(Instruction { label: r.name.clone(), value: format!("no connected processor offers it here (possible: {})", r.processors.join(", ")) }); }
            continue;
        }
        for p in connected {
            offer(PayMode { mode: mode.into(), title: if mode == "CARD" { format!("Card, wallet or net banking via {}", p.name) } else { format!("Local bank transfer via {}", p.name) },
                rails: vec![rail.into()], status: r.status.clone(), settlement: r.settlement.clone(),
                instructions: vec![Instruction { label: "Amount".into(), value: format!("{amount} {}", req.currency) }],
                link: Some(format!("{}?mode={}&processor={}", req.pay_url, mode.to_lowercase(), p.id)), qr_svg: None, processor: Some(p.id.clone()),
                notes: vec![format!("{} pays the money out to our bank after its fees ({}).", p.name, r.settlement)] }, &mut modes, &mut withheld);
        }
    }
    modes.sort_by_key(|m| sev(&m.status));
    Ok(BuiltRequest { request_id: req.request_id.clone(), reference, modes, withheld, verdict: route.verdict.clone(), summary: route.summary.clone() })
}

fn sev(s: &str) -> i32 { match s { "available" => 0, "needs_review" => 1, "needs_license" => 2, _ => 3 } }

#[cfg(test)]
mod tests {
    use super::*;
    use crate::routing::{route_options, RouteRequest, Rules};

    fn ev(kind: &str, id: &str, amount: i64, ccy: &str) -> ProcessorEvent {
        ProcessorEvent { processor: String::new(), event: String::new(), kind: kind.into(), id: id.into(), payment_id: None, request_ref: Some("PR-1".into()),
            amount_cents: amount, currency: ccy.into(), method: Some("upi".into()), utr: Some("UTR123".into()), fee_cents: 0, tax_cents: 0, error: None, payment_ids: vec![] }
    }

    #[test]
    fn every_builtin_profile_round_trips() {
        for p in builtin_profiles() {
            for kind in p.kinds.keys() {
                let ccy = if p.id == "stripe" || p.id == "paypal" { "USD" } else if p.id == "adyen" { "EUR" } else { "INR" };
                let mut e = ev(kind, "pay_001", 1_180_050, ccy);
                if kind == "settled" { e.fee_cents = 2_360; e.tax_cents = 425; e.payment_ids = vec!["pay_001".into()]; }
                if kind == "refunded" { e.payment_id = Some("pay_000".into()); }
                let body = sample_event(&p, &e).unwrap();
                let parsed = parse_events(&p, &body).unwrap();
                assert_eq!(parsed.events.len(), 1, "{} {kind}: {body}", p.id);
                let got = &parsed.events[0];
                assert_eq!(got.kind, *kind, "{} {kind}", p.id);
                assert_eq!(got.amount_cents, 1_180_050, "{} {kind}: {body}", p.id);
                assert_eq!(got.currency, ccy);
                assert_eq!(got.id, "pay_001");
                if p.kinds[kind].fields.contains_key("request_ref") { assert_eq!(got.request_ref.as_deref(), Some("PR-1"), "{} {kind}", p.id); }
                if kind == "settled" {
                    if p.kinds[kind].fields.contains_key("fee") { assert_eq!(got.fee_cents, 2_360); }
                    assert_eq!(got.payment_ids, vec!["pay_001".to_string()]);
                }
            }
        }
    }

    #[test]
    fn real_shaped_razorpay_payment_link_paid() {
        let p = builtin_profiles().into_iter().find(|p| p.id == "razorpay").unwrap();
        let body = r#"{"entity":"event","event":"payment_link.paid","payload":{"payment_link":{"entity":{"id":"plink_1","reference_id":"PR-acme-in-7"}},
            "payment":{"entity":{"id":"pay_29QQoUBi66xm2f","amount":5900000,"currency":"INR","method":"upi","fee":11800,"tax":1800,"notes":{},"acquirer_data":{"rrn":"634912345699"}}}}}"#;
        let e = &parse_events(&p, body).unwrap().events[0];
        assert_eq!((e.kind.as_str(), e.request_ref.as_deref(), e.amount_cents, e.fee_cents, e.utr.as_deref()), ("captured", Some("PR-acme-in-7"), 5_900_000, 11_800, Some("634912345699")));
    }

    #[test]
    fn adyen_failed_authorisation() {
        let p = builtin_profiles().into_iter().find(|p| p.id == "adyen").unwrap();
        let body = r#"{"live":"false","notificationItems":[{"NotificationRequestItem":{"eventCode":"AUTHORISATION","success":"false","pspReference":"X1","merchantReference":"PR-9","amount":{"value":1000,"currency":"EUR"},"reason":"Refused"}}]}"#;
        let e = &parse_events(&p, body).unwrap().events[0];
        assert_eq!(e.kind, "failed");
    }

    fn input(payer: &str, payee: &str, ccy: &str, amount: i64) -> RequestInput {
        let rules = Rules::default_rules();
        let route = route_options(&rules, &RouteRequest { from_country: payer.into(), to_country: payee.into(), currency: ccy.into(), amount_cents: amount,
            direction: "collect".into(), counterparty_name: Some("Buyer".into()), counterparty_bank_id: None, counterparty_region: None, purpose: None, license_ref: None, processors: vec![] }).unwrap();
        RequestInput { request_id: "PR-1".into(), invoice_id: "INV-1".into(), currency: ccy.into(), amount_cents: amount, payee_name: "Acme Foods Pvt Ltd".into(),
            payee_country: payee.into(), payee_vpa: Some("acmefoods@hdfcbank".into()), payer_name: "Buyer".into(), payer_country: payer.into(),
            accounts: vec![PayeeAccount { bank_name: "HDFC Bank".into(), account_no: "50200012345678".into(), bank_id: "HDFC0000123".into(), currency: "INR".into() },
                           PayeeAccount { bank_name: "HDFC Bank (EEFC)".into(), account_no: "50200099999999".into(), bank_id: "HDFCINBB".into(), currency: "USD".into() }],
            virtual_account: Some(PayeeAccount { bank_name: "HDFC Bank".into(), account_no: "ACMEIN0001".into(), bank_id: "HDFC0000123".into(), currency: "INR".into() }),
            processors: vec!["razorpay".into(), "stripe".into()], pay_url: "http://localhost:3000/pay/acme-in/tok".into(), route, modes: vec![] }
    }

    #[test]
    fn domestic_indian_request_offers_upi_va_bank_and_card() {
        let b = build_request(&input("IN", "IN", "INR", 5_900_000), &builtin_profiles()).unwrap();
        let ms: Vec<&str> = b.modes.iter().map(|m| m.mode.as_str()).collect();
        for m in ["UPI", "VA", "BANK_TRANSFER", "CARD"] { assert!(ms.contains(&m), "{m} missing from {ms:?}"); }
        let upi = b.modes.iter().find(|m| m.mode == "UPI").unwrap();
        assert!(upi.link.as_ref().unwrap().contains("tr=INV-1"));
        assert!(upi.qr_svg.as_ref().unwrap().starts_with("<?xml") || upi.qr_svg.as_ref().unwrap().contains("<svg"));
        assert!(!ms.contains(&"SWIFT"));
    }

    #[test]
    fn a_us_buyer_paying_an_indian_seller_in_usd() {
        let b = build_request(&input("US", "IN", "USD", 250_000), &builtin_profiles()).unwrap();
        let ms: Vec<&str> = b.modes.iter().map(|m| m.mode.as_str()).collect();
        assert!(ms.contains(&"SWIFT"));
        assert!(ms.contains(&"CARD")); // Razorpay international cards
        assert!(!ms.contains(&"UPI"));
        let sw = b.modes.iter().find(|m| m.mode == "SWIFT").unwrap();
        assert!(sw.instructions.iter().any(|i| i.label == "Purpose code"));
    }

    #[test]
    fn a_prohibited_route_offers_nothing() {
        let b = build_request(&input("IR", "IN", "USD", 250_000), &builtin_profiles()).unwrap();
        assert!(b.modes.is_empty());
        assert_eq!(b.verdict, "prohibited");
    }
}
