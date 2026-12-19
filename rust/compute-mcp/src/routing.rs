//! Which ways can this money legally move? Rails, cross-border corridors and sanctions regimes.
//!
//! `route_options` answers for one payment (payer country -> payee country, currency, amount, the counterparty and its
//! bank): every rail that could carry it (domestic, SEPA, SWIFT direct, a correspondent in a third country, processors,
//! rupee vostro, CIPS, ...), and for each one whether it is available, needs a compliance review, needs a license, is
//! prohibited, or is simply not possible. The rules are data (`rules/corridors.json`, overridable per installation), so
//! compliance keeps them current without a code change.
//!
//! The engine only ever offers legal routes. An indirect route through a third-country correspondent is shown as a
//! legitimate option only with full transparency (FATF R.16) and is never better than `needs_review`; nothing here
//! suggests a way to hide a destination or a listed party.
use crate::money::exponent;
use schemars::JsonSchema;
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

pub const DEFAULT_RULES: &str = include_str!("../rules/corridors.json");

// ---------- rules data ----------

#[derive(Debug, Clone, Deserialize)]
pub struct Rules {
    pub as_of: String,
    pub disclaimer: String,
    pub regimes: Vec<Regime>,
    pub countries: BTreeMap<String, Country>,
    pub sepa_zone: Vec<String>,
    pub rails: Vec<Rail>,
    pub processors: Vec<Processor>,
    #[serde(default)] pub processor_blocked_countries: Vec<String>,
    #[serde(default)] pub listed_parties: Vec<ListedParty>,
    #[serde(default)] pub permitted_purpose_notes: BTreeMap<String, String>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct Regime {
    pub id: String,
    pub name: String,
    #[serde(default)] pub applies_everywhere: bool,
    #[serde(default)] pub countries: Vec<String>,
    #[serde(default)] pub currencies: Vec<String>,
    #[serde(default)] pub comprehensive: BTreeMap<String, String>,
    #[serde(default)] pub targeted: BTreeMap<String, String>,
    #[serde(default)] pub regions: BTreeMap<String, String>,
    #[serde(default)] pub spfs: Option<String>,
    #[serde(default)] pub source: String,
}

#[derive(Debug, Clone, Deserialize)]
#[allow(dead_code)] // kept for the data's readers and later use (currency defaults)
pub struct Country {
    pub name: String,
    pub currency: String,
    pub swift: String, // full | partial | none
    #[serde(default)] pub cards: bool,
    #[serde(default)] pub processors: bool,
    #[serde(default)] pub outbound: Vec<String>,
    #[serde(default)] pub inbound: Vec<String>,
    #[serde(default)] pub notes: Vec<String>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct Rail {
    pub id: String,
    pub name: String,
    pub scope: String, // domestic | sepa | cross_border | pair | inr_trade | currency | russia | indirect | processor | processor_local
    #[serde(default)] pub countries: Vec<String>,
    #[serde(default)] pub currency: Option<String>,
    #[serde(default)] pub pairs: Vec<Vec<String>>,
    /// Limits in major units of the rail's currency (or `max_currency`).
    #[serde(default)] pub max: Option<i64>,
    #[serde(default)] pub min: Option<i64>,
    #[serde(default)] pub max_currency: Option<String>,
    pub settlement: String,
    #[serde(default)] pub cost: String,
    #[serde(default)] pub rank: i32,
    #[serde(default)] pub note: Option<String>,
    #[serde(default)] pub collect_only: bool,
}

#[derive(Debug, Clone, Deserialize)]
pub struct Processor {
    pub id: String,
    pub name: String,
    pub merchant_countries: Vec<String>,
    pub methods: Vec<String>,
    #[serde(default)] pub local_collection_currencies: Vec<String>,
    pub settlement: String,
}

#[derive(Debug, Clone, Deserialize)]
#[allow(dead_code)]
pub struct ListedParty {
    pub name: String,
    #[serde(default)] pub aliases: Vec<String>,
    #[serde(default)] pub bic_prefix: Option<String>,
    #[serde(default)] pub country: Option<String>,
    pub regimes: Vec<String>,
}

impl Rules {
    #[cfg(test)]
    pub fn default_rules() -> Rules {
        serde_json::from_str(DEFAULT_RULES).expect("built-in corridor rules parse")
    }

    /// The built-in rules with every `*.json` in `dir` merged over them, top-level key by key (an installation's own
    /// list of listed parties replaces the sample one, a `countries` map adds or replaces countries, and so on).
    pub fn load(dir: Option<&std::path::Path>) -> Result<Rules, String> {
        let mut base: serde_json::Value = serde_json::from_str(DEFAULT_RULES).map_err(|e| e.to_string())?;
        if let Some(d) = dir {
            if let Ok(rd) = std::fs::read_dir(d) {
                let mut files: Vec<_> = rd.flatten().map(|e| e.path()).filter(|p| p.extension().is_some_and(|x| x == "json")).collect();
                files.sort();
                for f in files {
                    let text = std::fs::read_to_string(&f).map_err(|e| format!("{}: {e}", f.display()))?;
                    let over: serde_json::Value = serde_json::from_str(&text).map_err(|e| format!("{}: {e}", f.display()))?;
                    if let (Some(b), Some(o)) = (base.as_object_mut(), over.as_object()) {
                        for (k, v) in o {
                            if k == "countries" {
                                if let (Some(bc), Some(oc)) = (b.get_mut(k).and_then(|x| x.as_object_mut()), v.as_object()) {
                                    for (ck, cv) in oc { bc.insert(ck.clone(), cv.clone()); }
                                    continue;
                                }
                            }
                            b.insert(k.clone(), v.clone());
                        }
                    }
                }
            }
        }
        serde_json::from_value(base).map_err(|e| format!("corridor rules: {e}"))
    }
}

// ---------- request and answer ----------

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema)]
pub struct RouteRequest {
    /// ISO country of the payer (who sends the money).
    pub from_country: String,
    /// ISO country of the payee (who receives it).
    pub to_country: String,
    pub currency: String,
    /// Minor units of `currency`.
    pub amount_cents: i64,
    /// pay (we pay a vendor) or collect (a customer pays us). Only changes the wording and which documents we need.
    #[serde(default = "d_dir")] pub direction: String,
    /// The other party's legal name, for screening.
    #[serde(default)] pub counterparty_name: Option<String>,
    /// The other party's bank: BIC (or IFSC), for screening and for SWIFT reachability.
    #[serde(default)] pub counterparty_bank_id: Option<String>,
    /// Region within the country when it matters (crimea, donetsk, luhansk, zaporizhzhia, kherson).
    #[serde(default)] pub counterparty_region: Option<String>,
    /// goods | services | humanitarian | medicine | agriculture | food | telecom | personal_remittance | salary ...
    #[serde(default)] pub purpose: Option<String>,
    /// A license or authorisation reference you hold (e.g. an OFAC specific license number).
    #[serde(default)] pub license_ref: Option<String>,
    /// Processors the tenant has an account with; empty = consider all.
    #[serde(default)] pub processors: Vec<String>,
}
fn d_dir() -> String { "pay".into() }

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema, PartialEq)]
pub struct RegimeFinding {
    pub regime: String,
    pub name: String,
    /// Why this regime applies to the payment (a party's country, the currency, always).
    pub applies_because: String,
    /// clear | needs_review | prohibited
    pub status: String,
    pub finding: String,
    pub source: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema, PartialEq)]
pub struct ScreeningHit {
    /// What matched: the counterparty name or its bank id.
    pub field: String,
    pub value: String,
    pub listed_as: String,
    pub regimes: Vec<String>,
    /// true when a regime that applies to this payment lists it (a hard stop); false = listed elsewhere only.
    pub applies: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema, PartialEq)]
pub struct RouteOption {
    pub rail: String,
    pub name: String,
    /// domestic | sepa | cross_border | pair | inr_trade | currency | russia | indirect | processor | processor_local
    pub kind: String,
    /// available | needs_review | needs_license | prohibited | unavailable
    pub status: String,
    pub settlement: String,
    pub cost: String,
    pub reasons: Vec<String>,
    /// Processors that can carry it, for processor routes.
    pub processors: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema, PartialEq)]
pub struct RouteResult {
    /// The worst finding across regimes and screening: available | needs_review | needs_license | prohibited
    pub verdict: String,
    pub summary: String,
    pub from_country: String,
    pub to_country: String,
    pub currency: String,
    pub amount_cents: i64,
    pub regimes: Vec<RegimeFinding>,
    pub screening: Vec<ScreeningHit>,
    /// Usable routes first (best first), then the rest with the reason they cannot be used.
    pub routes: Vec<RouteOption>,
    /// The best route that is `available`, if any.
    pub recommended: Option<String>,
    /// Documents and checks the payment needs on each side.
    pub requirements: Vec<String>,
    pub notes: Vec<String>,
    pub rules_as_of: String,
    pub disclaimer: String,
}

fn severity(s: &str) -> i32 {
    match s { "available" | "clear" => 0, "needs_review" => 1, "needs_license" => 2, "prohibited" => 3, _ => 4 }
}
fn worst<'a>(a: &'a str, b: &'a str) -> &'a str { if severity(b) > severity(a) { b } else { a } }

fn norm(s: &str) -> String {
    s.to_uppercase().chars().map(|c| if c.is_alphanumeric() { c } else { ' ' }).collect::<String>()
        .split_whitespace().filter(|w| !matches!(*w, "PJSC" | "JSC" | "OAO" | "PAO" | "AO" | "LLC" | "LTD" | "BANK" | "OF" | "THE")).collect::<Vec<_>>().join(" ")
}

/// Every token of a listed name (or alias) appears in the candidate. Deliberately simple and over-inclusive:
/// a person reviews every hit. Production screening uses the official lists with fuzzy matching.
fn name_matches(candidate: &str, listed: &str) -> bool {
    let c = norm(candidate);
    let l = norm(listed);
    if l.is_empty() { return false; }
    let ct: Vec<&str> = c.split(' ').collect();
    l.split(' ').all(|t| ct.contains(&t))
}

pub fn screen(rules: &Rules, name: Option<&str>, bank_id: Option<&str>, applicable: &[String]) -> Vec<ScreeningHit> {
    let mut hits = vec![];
    for p in &rules.listed_parties {
        let applies = p.regimes.iter().any(|r| applicable.contains(r));
        if let Some(n) = name.filter(|n| !n.trim().is_empty()) {
            if std::iter::once(&p.name).chain(p.aliases.iter()).any(|l| name_matches(n, l)) {
                hits.push(ScreeningHit { field: "counterparty_name".into(), value: n.into(), listed_as: p.name.clone(), regimes: p.regimes.clone(), applies });
            }
        }
        if let (Some(b), Some(pre)) = (bank_id.filter(|b| b.trim().len() >= 6), p.bic_prefix.as_ref()) {
            let b = b.trim().to_uppercase();
            if b.starts_with(pre.as_str()) || (pre.len() >= 8 && b.len() >= 8 && b[..8] == pre[..8]) {
                hits.push(ScreeningHit { field: "counterparty_bank_id".into(), value: b, listed_as: p.name.clone(), regimes: p.regimes.clone(), applies });
            }
        }
    }
    hits
}

pub fn route_options(rules: &Rules, req: &RouteRequest) -> Result<RouteResult, String> {
    let from = req.from_country.trim().to_uppercase();
    let to = req.to_country.trim().to_uppercase();
    let ccy = req.currency.trim().to_uppercase();
    if from.len() != 2 || to.len() != 2 { return Err("invalid_country: use ISO 3166 two-letter codes".into()); }
    if ccy.len() != 3 { return Err("invalid_currency: use an ISO 4217 code".into()); }
    if req.amount_cents <= 0 { return Err("invalid_amount: amount_cents must be positive".into()); }
    let cf = rules.countries.get(&from);
    let ct = rules.countries.get(&to);
    let mut notes: Vec<String> = vec![];
    for (code, c) in [(&from, cf), (&to, ct)] {
        if c.is_none() { notes.push(format!("{code} is not in the rules data: only UN measures and the currency's regime were checked. Add it in config/corridors.")); }
    }
    let region = req.counterparty_region.as_deref().map(|r| r.trim().to_lowercase()).filter(|r| !r.is_empty());

    // 1. Which regimes apply: UN always; the regime of each party's country; the regime of the currency.
    let mut applicable: Vec<(&Regime, String)> = vec![];
    for r in &rules.regimes {
        let mut why = vec![];
        if r.applies_everywhere { why.push("applies to everyone".to_string()); }
        if r.countries.contains(&from) { why.push(format!("the payer is in {from}")); }
        if r.countries.contains(&to) { why.push(format!("the payee is in {to}")); }
        if r.currencies.contains(&ccy) { why.push(format!("{ccy} clears through {}", r.id)); }
        if !why.is_empty() { applicable.push((r, why.join("; "))); }
    }
    let applicable_ids: Vec<String> = applicable.iter().map(|(r, _)| r.id.clone()).collect();

    // 2. Each regime's view of the two countries (and the region).
    let mut verdict = "available".to_string();
    let mut findings = vec![];
    for (r, why) in &applicable {
        let mut status = "clear";
        let mut text: Vec<String> = vec![];
        for c in [&from, &to] {
            if r.countries.contains(c) { continue; } // a regime does not sanction its own territory
            if let Some(t) = r.comprehensive.get(c.as_str()) { status = worst(status, "prohibited"); text.push(t.clone()); }
            else if let Some(t) = r.targeted.get(c.as_str()) { status = worst(status, "needs_review"); text.push(t.clone()); }
        }
        if let Some(reg) = &region {
            if let Some(t) = r.regions.get(reg) { status = worst(status, "prohibited"); text.push(t.clone()); }
        }
        if text.is_empty() { text.push("no measures against either country".into()); }
        verdict = worst(&verdict, status).to_string();
        findings.push(RegimeFinding { regime: r.id.clone(), name: r.name.clone(), applies_because: why.clone(), status: status.into(),
            finding: text.join(" "), source: r.source.clone() });
    }

    // 3. Screening of the counterparty and its bank.
    let hits = screen(rules, req.counterparty_name.as_deref(), req.counterparty_bank_id.as_deref(), &applicable_ids);
    for h in &hits {
        if h.applies {
            verdict = worst(&verdict, "prohibited").to_string();
        } else {
            verdict = worst(&verdict, "needs_review").to_string();
            notes.push(format!("{} is listed by {} (not a regime that applies here): secondary-sanctions risk, and most banks will refuse it.", h.listed_as, h.regimes.join(", ")));
        }
    }
    if req.counterparty_name.as_deref().unwrap_or("").trim().is_empty() && from != to {
        notes.push("No counterparty name given: screen the counterparty before paying.".into());
    }

    // A license turns a prohibition into "valid only under that license": compliance checks it covers this payment.
    if verdict == "prohibited" {
        if let Some(l) = req.license_ref.as_deref().filter(|l| !l.trim().is_empty()) {
            verdict = "needs_license".into();
            notes.push(format!("License {l} recorded: the payment may proceed only if it covers this exact payment; compliance must confirm."));
        }
    }
    if let Some(p) = req.purpose.as_deref().map(|p| p.trim().to_lowercase()) {
        if let Some(n) = rules.permitted_purpose_notes.get(&p) {
            if verdict != "available" { notes.push(n.clone()); }
        }
    }

    // 4. Candidate routes.
    let blocked = |c: &str| rules.processor_blocked_countries.iter().any(|b| b == c);
    let in_sepa = |c: &str| rules.sepa_zone.iter().any(|z| z == c);
    let swift = |c: Option<&Country>| c.map(|x| x.swift.as_str()).unwrap_or("full").to_string();
    let processors: Vec<&Processor> = rules.processors.iter()
        .filter(|p| req.processors.is_empty() || req.processors.iter().any(|x| x.eq_ignore_ascii_case(&p.id))).collect();
    let mut routes: Vec<(i32, RouteOption)> = vec![];
    let collect = req.direction == "collect";
    for rail in &rules.rails {
        let mut status = "available".to_string();
        let mut reasons: Vec<String> = vec![];
        let mut procs: Vec<String> = vec![];
        let applicable_rail = match rail.scope.as_str() {
            "domestic" => from == to && rail.countries.contains(&from) && rail.currency.as_deref() == Some(ccy.as_str()),
            "sepa" => in_sepa(&from) && in_sepa(&to) && rail.currency.as_deref() == Some(ccy.as_str()),
            "pair" => rail.pairs.iter().any(|p| (p[0] == from && p[1] == to) || (p[0] == to && p[1] == from)),
            "inr_trade" => ccy == "INR" && (from == "IN") != (to == "IN"),
            "currency" => rail.currency.as_deref() == Some(ccy.as_str()) && from != to,
            "russia" => from != to && (from == "RU" || to == "RU"),
            "cross_border" | "indirect" => from != to,
            "processor" | "processor_local" => true,
            _ => false,
        };
        if !applicable_rail { continue; }
        if rail.collect_only && !collect { continue; }
        // amount limits
        let lim_ccy = rail.max_currency.clone().or(rail.currency.clone()).unwrap_or(ccy.clone());
        if lim_ccy == ccy {
            let scale = 10i64.pow(exponent(&ccy));
            if let Some(m) = rail.max { if req.amount_cents > m * scale { status = "unavailable".into(); reasons.push(format!("above the {} limit of {} {}", rail.name, m, ccy)); } }
            if let Some(m) = rail.min { if req.amount_cents < m * scale { status = "unavailable".into(); reasons.push(format!("below the {} minimum of {} {}", rail.name, m, ccy)); } }
        }
        match rail.scope.as_str() {
            "cross_border" => {
                for (c, cc) in [(&from, cf), (&to, ct)] {
                    match swift(cc).as_str() {
                        "none" => { status = "unavailable".into(); reasons.push(format!("banks in {c} are not on SWIFT")); }
                        "partial" => {
                            status = worst(&status, "needs_review").to_string();
                            reasons.push(format!("many banks in {c} are cut off from SWIFT: confirm the bank is reachable and not listed"));
                        }
                        _ => {}
                    }
                }
                if in_sepa(&from) && in_sepa(&to) && ccy == "EUR" { reasons.push("SEPA is cheaper for EUR inside the SEPA zone".into()); }
            }
            "indirect" => {
                // Only worth showing when the direct route is impaired; never better than needs_review.
                let impaired = swift(cf) != "full" || swift(ct) != "full";
                if !impaired { continue; }
                if swift(cf) == "none" || swift(ct) == "none" {
                    status = "unavailable".into();
                    reasons.push("no correspondent may lawfully serve banks cut off from SWIFT under the regimes that apply".into());
                } else {
                    status = worst(&status, "needs_review").to_string();
                    reasons.push("legal only with every party and bank in the chain screened, a permitted purpose, and full payer, payee and destination data in the message".into());
                    reasons.push("the correspondent's own country's sanctions also apply, and the correspondent may refuse".into());
                }
            }
            "russia" => {
                let bans: Vec<&str> = applicable.iter().filter(|(r, _)| r.id != "UN" && r.spfs.is_some()).map(|(r, _)| r.id.as_str()).collect();
                if !bans.is_empty() {
                    status = "prohibited".into();
                    for (r, _) in applicable.iter().filter(|(r, _)| r.spfs.is_some()) { reasons.push(r.spfs.clone().unwrap()); }
                } else {
                    status = worst(&status, "needs_review").to_string();
                    reasons.push("not offered by default: OFAC has warned that banks using SPFS take on US sanctions risk".into());
                }
            }
            "inr_trade" => {
                let other = if from == "IN" { &to } else { &from };
                reasons.push(format!("needs an Indian AD bank with a rupee vostro relationship with a bank in {other}"));
                if applicable.iter().any(|(r, _)| !matches!(r.id.as_str(), "UN" | "IN")) {
                    reasons.push("another regime also applies to this payment; its findings above still bind".into());
                }
            }
            "processor" | "processor_local" => {
                let payee = &to;
                let payer = &from;
                if blocked(payer) || blocked(payee) {
                    status = "unavailable".into();
                    reasons.push(format!("processors do not serve {}", if blocked(payer) { payer } else { payee }));
                } else if !cf.map(|c| c.processors).unwrap_or(true) && rail.scope == "processor_local" {
                    status = "unavailable".into();
                    reasons.push(format!("no processor offers local collection in {payer}"));
                } else if rail.scope == "processor" && !cf.map(|c| c.cards).unwrap_or(true) {
                    status = "unavailable".into();
                    reasons.push(format!("cards issued in {payer} do not work internationally"));
                } else {
                    for p in &processors {
                        let ok = p.merchant_countries.contains(payee) && match rail.scope.as_str() {
                            "processor" => p.methods.iter().any(|m| m.contains("CARD") || m == "PAYPAL_WALLET"),
                            _ => p.local_collection_currencies.contains(&ccy) && (p.methods.iter().any(|m| m == "LOCAL_RECEIVE_ACCOUNT" || m == "BANK_TRANSFER")),
                        };
                        if ok { procs.push(p.name.clone()); }
                    }
                    if procs.is_empty() {
                        status = "unavailable".into();
                        reasons.push(if rail.scope == "processor" { format!("no configured processor accepts payments for a payee in {payee}") }
                                     else { format!("no configured processor offers {ccy} local collection for a payee in {payee}") });
                    }
                    if from == to && rail.scope == "processor_local" { continue; }
                }
            }
            _ => {}
        }
        if let Some(n) = &rail.note { reasons.push(n.clone()); }
        // The payment's own verdict caps every route.
        let final_status = if status == "unavailable" { status.clone() } else { worst(&status, &verdict).to_string() };
        routes.push((rail.rank, RouteOption { rail: rail.id.clone(), name: rail.name.clone(), kind: rail.scope.clone(), status: final_status,
            settlement: rail.settlement.clone(), cost: rail.cost.clone(), reasons, processors: procs }));
    }
    routes.sort_by_key(|(rank, r)| (severity(&r.status), *rank));
    let routes: Vec<RouteOption> = routes.into_iter().map(|(_, r)| r).collect();
    let recommended = routes.iter().find(|r| r.status == "available").map(|r| r.rail.clone());

    // 5. Paperwork on each side.
    let mut requirements = vec![];
    if from != to {
        if let Some(c) = cf { requirements.extend(c.outbound.iter().map(|s| format!("{} ({}): {}", c.name, if collect { "payer" } else { "us, paying" }, s))); }
        if let Some(c) = ct { requirements.extend(c.inbound.iter().map(|s| format!("{} ({}): {}", c.name, if collect { "us, receiving" } else { "payee" }, s))); }
        requirements.push("Screen the counterparty, its owners (50% rule) and every bank in the chain against the lists of every regime above.".into());
    }
    for c in [cf, ct].into_iter().flatten() { notes.extend(c.notes.iter().cloned()); }
    notes.dedup();

    let summary = match verdict.as_str() {
        "available" => match &recommended { Some(r) => format!("Clear to proceed. Best route: {r}."), None => "No sanctions finding, but no rail fits this payment.".into() },
        "needs_review" => format!("Compliance review needed before any route is used ({}).",
            findings.iter().filter(|f| f.status != "clear").map(|f| f.regime.clone()).chain(hits.iter().map(|h| format!("listed: {}", h.listed_as))).collect::<Vec<_>>().join(", ")),
        "needs_license" => "Allowed only under the license you cited; compliance must confirm it covers this payment.".into(),
        _ => format!("Prohibited: {}. Do not route it another way.",
            findings.iter().filter(|f| f.status == "prohibited").map(|f| f.regime.clone())
                .chain(hits.iter().filter(|h| h.applies).map(|h| format!("{} is listed", h.listed_as))).collect::<Vec<_>>().join(", ")),
    };
    Ok(RouteResult { verdict, summary, from_country: from, to_country: to, currency: ccy, amount_cents: req.amount_cents, regimes: findings,
        screening: hits, routes, recommended, requirements, notes, rules_as_of: rules.as_of.clone(), disclaimer: rules.disclaimer.clone() })
}

#[cfg(test)]
mod tests {
    use super::*;
    fn req(from: &str, to: &str, ccy: &str, major: i64) -> RouteRequest {
        RouteRequest { from_country: from.into(), to_country: to.into(), currency: ccy.into(), amount_cents: major * 100, direction: "pay".into(),
            counterparty_name: Some("Test Counterparty Ltd".into()), counterparty_bank_id: None, counterparty_region: None, purpose: None, license_ref: None, processors: vec![] }
    }
    fn status<'a>(r: &'a RouteResult, rail: &str) -> &'a str { r.routes.iter().find(|x| x.rail == rail).map(|x| x.status.as_str()).unwrap_or("absent") }

    #[test]
    fn rules_parse() { let r = Rules::default_rules(); assert!(r.regimes.len() >= 5); assert!(r.countries.contains_key("RU")); }

    #[test]
    fn india_domestic_prefers_upi_and_respects_limits() {
        let rules = Rules::default_rules();
        let small = route_options(&rules, &req("IN", "IN", "INR", 50_000)).unwrap();
        assert_eq!(small.verdict, "available");
        assert_eq!(small.recommended.as_deref(), Some("UPI"));
        assert_eq!(status(&small, "RTGS"), "unavailable"); // below ₹2 lakh
        let big = route_options(&rules, &req("IN", "IN", "INR", 1_000_000)).unwrap();
        assert_eq!(status(&big, "UPI"), "unavailable");
        assert_eq!(big.recommended.as_deref(), Some("RTGS"));
        assert!(big.routes.iter().all(|r| r.rail != "SWIFT"));
    }

    #[test]
    fn us_to_russia_needs_review_and_never_offers_cards_or_spfs() {
        let rules = Rules::default_rules();
        let r = route_options(&rules, &req("US", "RU", "USD", 5_000)).unwrap();
        assert_eq!(r.verdict, "needs_review");
        assert!(r.recommended.is_none());
        assert_eq!(status(&r, "SWIFT"), "needs_review");
        assert_eq!(status(&r, "CORRESPONDENT"), "needs_review");
        assert_eq!(status(&r, "CARD"), "unavailable");
        assert_eq!(status(&r, "SPFS"), "prohibited");
        assert!(r.regimes.iter().any(|f| f.regime == "US" && f.status == "needs_review"));
    }

    #[test]
    fn a_listed_russian_bank_is_a_hard_stop() {
        let rules = Rules::default_rules();
        let mut q = req("US", "RU", "USD", 5_000);
        q.counterparty_bank_id = Some("SABRRUMMXXX".into());
        let r = route_options(&rules, &q).unwrap();
        assert_eq!(r.verdict, "prohibited");
        assert!(r.screening.iter().any(|h| h.listed_as == "Sberbank" && h.applies));
        assert!(r.routes.iter().all(|x| x.status == "prohibited" || x.status == "unavailable"));
    }

    #[test]
    fn india_to_russia_in_rupees_goes_through_a_vostro_account() {
        let rules = Rules::default_rules();
        let r = route_options(&rules, &req("IN", "RU", "INR", 500_000)).unwrap();
        assert_eq!(r.verdict, "available");
        assert_eq!(r.recommended.as_deref(), Some("SRVA"));
        // in USD the US regime applies through the currency
        let usd = route_options(&rules, &req("IN", "RU", "USD", 5_000)).unwrap();
        assert_eq!(usd.verdict, "needs_review");
        assert!(usd.regimes.iter().any(|f| f.regime == "US" && f.applies_because.contains("USD")));
        // a US-listed bank in a rupee payment: not binding on India, but flagged
        let mut q = req("IN", "RU", "INR", 500_000);
        q.counterparty_bank_id = Some("VTBRRUMM".into());
        let v = route_options(&rules, &q).unwrap();
        assert_eq!(v.verdict, "needs_review");
        assert!(v.screening.iter().any(|h| !h.applies));
    }

    #[test]
    fn embargoed_countries_are_prohibited_and_a_license_only_softens_to_needs_license() {
        let rules = Rules::default_rules();
        let r = route_options(&rules, &req("US", "IR", "USD", 1_000)).unwrap();
        assert_eq!(r.verdict, "prohibited");
        assert!(r.summary.starts_with("Prohibited"));
        let mut q = req("US", "CU", "USD", 1_000);
        q.license_ref = Some("CU-2026-1234".into());
        assert_eq!(route_options(&rules, &q).unwrap().verdict, "needs_license");
        // EUR to Iran from Germany: EU targeted, not a full embargo
        assert_eq!(route_options(&rules, &req("DE", "IR", "EUR", 1_000)).unwrap().verdict, "needs_review");
    }

    #[test]
    fn occupied_regions_are_prohibited() {
        let rules = Rules::default_rules();
        let mut q = req("DE", "UA", "EUR", 1_000);
        assert_eq!(route_options(&rules, &q).unwrap().verdict, "available");
        q.counterparty_region = Some("Crimea".into());
        assert_eq!(route_options(&rules, &q).unwrap().verdict, "prohibited");
    }

    #[test]
    fn sepa_inside_the_zone_and_processors_for_cards() {
        let rules = Rules::default_rules();
        let r = route_options(&rules, &req("DE", "FR", "EUR", 20_000)).unwrap();
        assert_eq!(r.recommended.as_deref(), Some("SEPA_INST"));
        let mut c = req("US", "IN", "USD", 2_000);
        c.direction = "collect".into();
        let r = route_options(&rules, &c).unwrap();
        assert_eq!(r.verdict, "available");
        let card = r.routes.iter().find(|x| x.rail == "CARD").unwrap();
        assert!(card.processors.iter().any(|p| p == "Razorpay"));
        assert!(r.requirements.iter().any(|q| q.contains("FIRC")));
    }

    #[test]
    fn screening_by_name() {
        let rules = Rules::default_rules();
        let mut q = req("GB", "AE", "GBP", 1_000);
        q.counterparty_name = Some("PJSC Lukoil Trading".into());
        let r = route_options(&rules, &q).unwrap();
        assert_eq!(r.verdict, "prohibited");
    }
}
