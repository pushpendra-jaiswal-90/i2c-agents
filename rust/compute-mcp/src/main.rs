//! Rust MCP servers for the compute-heavy I2C work (AR and AP).
//!   SERVER=bank-remittance  read bank files from any bank and format in INBOX_DIR; remittances; bank id checks
//!   SERVER=scoring          deterministic payment matcher
//!   SERVER=payments         AP: build pain.001 / bank upload files into OUTBOX_DIR; parse pain.002 status;
//!                           route options per corridor (rails, sanctions regimes, screening); payment requests; processor events
//!   SERVER=documents        per-tenant invoice / credit note / payment advice rendering; GST and e-invoice JSON
mod bai2;
mod edi820;
mod matcher;
mod money;
mod txn;
mod narration;
mod validate;
mod iso20022;
mod swift_mt;
mod upi;
mod bank_csv;
mod gst;
mod documents;
mod risk;
mod detect;
mod routing;
mod collect;
mod forecast;
mod ranker;

use std::{path::PathBuf, sync::Arc};

use rmcp::{
    Json, ServerHandler,
    handler::server::{router::tool::ToolRouter, wrapper::Parameters},
    tool, tool_handler, tool_router,
    transport::streamable_http_server::{
        StreamableHttpServerConfig, StreamableHttpService, session::local::LocalSessionManager,
    },
};
use schemars::JsonSchema;
use serde::{Deserialize, Serialize};

// ---------- bank-remittance ----------

#[derive(Clone)]
pub struct BankRemittance {
    inbox: PathBuf,
    profiles: PathBuf,
    event_profiles: PathBuf,
    tool_router: ToolRouter<Self>,
}

#[derive(Serialize, Deserialize, JsonSchema)]
pub struct BankItemsRequest {
    /// Tenant whose bank files to read (INBOX_DIR/<tenant_id>/).
    pub tenant_id: String,
    /// CRDT for receipts (AR, default), DBIT for payments out (AP), ALL for both.
    #[serde(default)]
    pub direction: Option<String>,
}

#[derive(Serialize, Deserialize, JsonSchema)]
pub struct FileError {
    pub file: String,
    pub error: String,
}

#[derive(Serialize, Deserialize, JsonSchema)]
pub struct BankItems {
    pub items: Vec<txn::BankTxn>,
    pub files: Vec<String>,
    /// Files that could not be read; the rest are still returned.
    pub errors: Vec<FileError>,
    /// Transactions reported twice (e.g. intraday camt.052 then end-of-day camt.053) and dropped.
    pub duplicates_dropped: usize,
}

#[derive(Serialize, Deserialize, JsonSchema)]
pub struct RemittanceRequest {
    pub tenant_id: String,
    /// The bank reference of the payment (bank_ref from get_bank_items).
    pub bank_ref: String,
}

#[derive(Serialize, Deserialize, JsonSchema)]
pub struct RemittanceLookup {
    pub found: bool,
    pub source_file: Option<String>,
    pub remittance: Option<edi820::Remittance>,
}

#[derive(Serialize, Deserialize, JsonSchema)]
pub struct ParseRequest {
    /// auto (detect from the content) | bai2 | camt | pacs.008 | mt940 | mt103 | upi | json | csv.
    /// Use this for files, uploads and API payloads pushed by a bank or a UPI provider.
    pub format: String,
    pub content: String,
    /// csv: a bank profile id from PROFILES_DIR. json/upi: an event profile id from EVENT_PROFILES_DIR (razorpay,
    /// cashfree, bank-api ...). Optional: CSV columns are auto-detected, and JSON is matched against every profile.
    #[serde(default)]
    pub profile: Option<String>,
}

#[derive(Serialize, Deserialize, JsonSchema)]
pub struct Parsed {
    pub items: Vec<txn::BankTxn>,
    pub remittances: Vec<txn::EmbeddedRemittance>,
    /// Notifications that were not money received (failed, pending, other event types).
    pub skipped: usize,
    /// The format that was read (detected when the request said auto).
    #[serde(default)]
    pub format: String,
    /// The event or CSV profile used, if any.
    #[serde(default)]
    pub profile: Option<String>,
    /// Why the format was chosen.
    #[serde(default)]
    pub detected: String,
}

#[derive(Serialize, Deserialize, JsonSchema)]
pub struct ValidateRequest {
    /// ifsc | bic | iban | vpa | account_in
    pub kind: String,
    pub value: String,
}

/// Tenant ids become directory names: allow only [a-z0-9-_].
fn tenant_dir(root: &PathBuf, tenant: &str) -> Result<PathBuf, String> {
    if tenant.is_empty() || !tenant.chars().all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == '-' || c == '_') {
        return Err(format!("invalid_tenant: {tenant}"));
    }
    Ok(root.join(tenant))
}

fn bai_to_txn(b: bai2::BankItem, file: &str) -> txn::BankTxn {
    txn::BankTxn {
        bank_ref: b.bank_ref, currency: "USD".into(), amount_cents: b.amount_cents,
        direction: if b.type_code.starts_with('4') || b.type_code.starts_with('5') { "DBIT".into() } else { "CRDT".into() },
        booking_date: b.as_of_date.clone(), value_date: b.as_of_date, rail: "ACH".into(), customer_id: Some(b.customer_id),
        narrative: b.text, source_format: "bai2".into(), source_file: Some(file.into()), ..Default::default()
    }
}

impl BankRemittance {
    fn csv_profile(&self, id: Option<&str>) -> Result<bank_csv::CsvProfile, String> {
        match id {
            None => Ok(bank_csv::CsvProfile::default()),
            Some(id) => {
                let p = self.profiles.join(format!("{id}.json"));
                let t = std::fs::read_to_string(&p).map_err(|e| format!("unknown_profile: {id} ({e})"))?;
                let mut prof: bank_csv::CsvProfile = serde_json::from_str(&t).map_err(|e| format!("bad_profile {id}: {e}"))?;
                if prof.id.is_empty() { prof.id = id.into(); }
                Ok(prof)
            }
        }
    }

    /// Event profiles (UPI PSPs, bank APIs): every <id>.json in EVENT_PROFILES_DIR, then the shipped ones it does not
    /// replace, then the NPCI-style default.
    fn event_profiles(&self) -> Vec<upi::UpiProfile> {
        let mut out: Vec<upi::UpiProfile> = vec![];
        if let Ok(rd) = std::fs::read_dir(&self.event_profiles) {
            let mut paths: Vec<PathBuf> = rd.filter_map(|e| e.ok().map(|e| e.path())).filter(|p| p.extension().is_some_and(|x| x == "json")).collect();
            paths.sort();
            for p in paths {
                let Ok(t) = std::fs::read_to_string(&p) else { continue };
                let Ok(mut prof) = serde_json::from_str::<upi::UpiProfile>(&t) else { eprintln!("bad event profile {}", p.display()); continue };
                if prof.id.is_empty() { prof.id = p.file_stem().unwrap().to_string_lossy().into(); }
                out.push(prof);
            }
        }
        for b in upi::builtin() {
            if !out.iter().any(|p| p.id == b.id) { out.push(b); }
        }
        let mut d = upi::UpiProfile::default();
        d.id = "upi-default".into();
        out.push(d);
        out
    }

    fn event_profile(&self, id: Option<&str>, text: &str) -> Result<upi::UpiProfile, String> {
        let all = self.event_profiles();
        match id {
            Some(id) if !id.is_empty() => all.into_iter().find(|p| p.id == id).ok_or(format!("unknown_profile: {id} (add config/event-profiles/{id}.json)")),
            _ => match all.iter().find(|p| upi::fits(text, p)) {
                Some(p) => Ok(p.clone()),
                // a provider's event that is not money received (payment.failed ...): read with its profile, 0 payments
                None => all.into_iter().find(|p| upi::recognises(text, p))
                    .ok_or("unknown_json: no event profile fits this payload; add one in config/event-profiles".to_string()),
            },
        }
    }

    fn parse_any(&self, format: &str, text: &str, profile: Option<&str>) -> Result<Parsed, String> {
        let (format, detected) = if format == "auto" {
            let d = detect::detect("", text);
            match d.format {
                Some(f) => (f, d.reason),
                None => return Err(format!("unknown_format: {}", d.reason)),
            }
        } else { (format.to_string(), "as requested".to_string()) };
        let mut used = None;
        let (items, remittances, skipped) = match format.as_str() {
            "bai2" => (bai2::parse(text)?.into_iter().map(|b| bai_to_txn(b, "")).collect(), vec![], 0),
            "camt" => { let (t, r) = iso20022::parse_camt(text)?; (t, r, 0) }
            "pacs.008" => { let (t, r) = iso20022::parse_pacs008(text)?; (t, r, 0) }
            "mt940" | "mt942" => (swift_mt::parse_mt940(text)?, vec![], 0),
            "mt103" => { let (t, r) = swift_mt::parse_mt103(text)?; (vec![t], r.into_iter().collect(), 0) }
            "upi" | "json" => {
                let p = self.event_profile(profile, text)?;
                used = Some(p.id.clone());
                let (t, s) = upi::parse_notifications(text, &p)?;
                (t, vec![], s)
            }
            "csv" => { used = profile.map(String::from); (bank_csv::parse(text, &self.csv_profile(profile)?)?, vec![], 0) }
            "edi820" => (vec![], vec![], 0), // remittance only: read by get_remittance
            "pain.002" | "pain.001" => return Err(format!("not_a_receipt: {format} is an AP payment file; use the AP status step")),
            other => return Err(format!("unknown_format: {other} (auto, bai2, camt, pacs.008, mt940, mt103, upi, json, csv)")),
        };
        Ok(Parsed { items, remittances, skipped, format, profile: used, detected })
    }

    fn scan(&self, tenant: &str) -> Result<(Vec<txn::BankTxn>, Vec<txn::EmbeddedRemittance>, Vec<String>, Vec<FileError>), String> {
        let dir = tenant_dir(&self.inbox, tenant)?;
        let mut paths: Vec<PathBuf> = std::fs::read_dir(&dir).map_err(|e| format!("inbox_unreadable: {e}"))?
            .filter_map(|e| e.ok().map(|e| e.path())).filter(|p| p.is_file()).collect();
        paths.sort();
        let (mut items, mut rems, mut files, mut errors) = (vec![], vec![], vec![], vec![]);
        for p in paths {
            let name = p.file_name().unwrap().to_string_lossy().to_string();
            let Ok(text) = std::fs::read_to_string(&p) else { errors.push(FileError { file: name, error: "not UTF-8 text".into() }); continue };
            // Decided by content, so an upload or a pushed event is read whatever it is called.
            let d = detect::detect(&name, &text);
            let Some(fmt) = d.format else {
                if !name.starts_with('.') && !name.ends_with(".md") {
                    errors.push(FileError { file: name, error: format!("unrecognised: {}", d.reason) });
                }
                continue;
            };
            if fmt == "edi820" { continue; } // remittance advices, read by get_remittance
            if !d.receipts { errors.push(FileError { file: name, error: format!("skipped: {}", d.reason) }); continue; }
            // CSV and JSON files may name their profile: "<profile>__anything.csv", "<profile>__razorpay-....json"
            let profile = name.split_once("__").map(|(a, _)| a.to_string()).filter(|_| fmt == "csv" || fmt == "json");
            match self.parse_any(&fmt, &text, profile.as_deref()) {
                Ok(mut parsed) => {
                    for t in parsed.items.iter_mut() {
                        t.source_file = Some(name.clone());
                        if fmt == "bai2" { t.source_format = "bai2".into(); }
                    }
                    items.extend(parsed.items);
                    rems.extend(parsed.remittances);
                    files.push(name);
                }
                Err(e) => errors.push(FileError { file: name, error: e }),
            }
        }
        Ok((items, rems, files, errors))
    }
}

#[tool_router(router = tool_router)]
impl BankRemittance {
    fn new(inbox: PathBuf, profiles: PathBuf, event_profiles: PathBuf) -> Self {
        Self { inbox, profiles, event_profiles, tool_router: Self::tool_router() }
    }

    #[tool(name = "get_bank_items", description = "Read every bank file in the inbox, from any bank and format (BAI2, ISO 20022 camt.052/053/054, SWIFT MT940/942/103, UPI notifications, Indian bank CSV exports), and return normalized transactions in minor units. Duplicates across intraday and end-of-day reports are dropped.")]
    async fn get_bank_items(&self, Parameters(req): Parameters<BankItemsRequest>) -> Result<Json<BankItems>, String> {
        let (all, _, files, errors) = self.scan(&req.tenant_id)?;
        let want = req.direction.unwrap_or_else(|| "CRDT".into()).to_ascii_uppercase();
        let mut seen: std::collections::HashMap<(String, i64, String), usize> = std::collections::HashMap::new();
        let mut items: Vec<txn::BankTxn> = vec![];
        let mut dups = 0;
        for t in all {
            if want != "ALL" && t.direction != want { continue; }
            match seen.get(&(t.bank_ref.clone(), t.amount_cents, t.direction.clone())) {
                Some(&i) => {
                    dups += 1;
                    items[i].also_in.push(txn::AlsoIn { source_format: t.source_format.clone(), source_file: t.source_file.clone() });
                }
                None => {
                    seen.insert((t.bank_ref.clone(), t.amount_cents, t.direction.clone()), items.len());
                    items.push(t);
                }
            }
        }
        Ok(Json(BankItems { items, files, errors, duplicates_dropped: dups }))
    }

    #[tool(name = "get_remittance", description = "Find the remittance advice for one payment, by bank reference: an EDI 820 file, or structured remittance carried inside the bank message (ISO 20022 RmtInf/Strd, MT103 :70:). Returns found=false if the customer sent none.")]
    async fn get_remittance(&self, Parameters(req): Parameters<RemittanceRequest>) -> Result<Json<RemittanceLookup>, String> {
        let dir = tenant_dir(&self.inbox, &req.tenant_id)?;
        let mut paths: Vec<PathBuf> = std::fs::read_dir(&dir).map_err(|e| format!("inbox_unreadable: {e}"))?
            .filter_map(|e| e.ok().map(|e| e.path())).filter(|p| p.is_file()).collect();
        paths.sort();
        for p in paths {
            let Ok(text) = std::fs::read_to_string(&p) else { continue };
            let name = p.file_name().unwrap().to_string_lossy().to_string();
            if detect::detect(&name, &text).format.as_deref() != Some("edi820") { continue; }
            if !text.contains(&format!("TRN*1*{}~", req.bank_ref)) {
                continue;
            }
            let name = p.file_name().unwrap().to_string_lossy().to_string();
            let rem = edi820::parse(&text).map_err(|e| format!("edi820_parse_error in {name}: {e}"))?;
            return Ok(Json(RemittanceLookup { found: true, source_file: Some(name), remittance: Some(rem) }));
        }
        let (items, rems, _, _) = self.scan(&req.tenant_id)?;
        if let Some(r) = rems.into_iter().find(|r| r.bank_ref == req.bank_ref) {
            let t = items.iter().find(|t| t.bank_ref == req.bank_ref);
            let total: i64 = r.lines.iter().map(|l| l.paid_cents).sum();
            return Ok(Json(RemittanceLookup {
                found: true, source_file: t.and_then(|t| t.source_file.clone()),
                remittance: Some(edi820::Remittance { trace_ref: r.bank_ref, payer_id: t.and_then(|t| t.counterparty_name.clone()).unwrap_or_default(), total_cents: total, lines: r.lines }),
            }));
        }
        Ok(Json(RemittanceLookup { found: false, source_file: None, remittance: None }))
    }

    #[tool(name = "parse_statement", description = "Parse one bank file, upload or pushed payload (a UPI PSP webhook, a bank API credit alert, camt.054, pacs.008, MT103 ...) into normalized transactions and any embedded remittance. format=auto detects the format from the content; JSON is matched against the event profiles. Read-only.")]
    async fn parse_statement(&self, Parameters(req): Parameters<ParseRequest>) -> Result<Json<Parsed>, String> {
        self.parse_any(&req.format, &req.content, req.profile.as_deref()).map(Json)
    }

    #[tool(name = "validate_bank_id", description = "Check a bank identifier before money moves: IFSC, BIC, IBAN (mod 97), UPI VPA or an Indian account number.")]
    async fn validate_bank_id(&self, Parameters(req): Parameters<ValidateRequest>) -> Result<Json<validate::Validation>, String> {
        validate::check(&req.kind, &req.value).map(Json)
    }
}

#[tool_handler(router = self.tool_router)]
impl ServerHandler for BankRemittance {}

// ---------- payments (AP) ----------

#[derive(Clone)]
pub struct Payments {
    outbox: PathBuf,
    rules: Arc<routing::Rules>,
    processors: Arc<Vec<collect::ProcessorProfile>>,
    tool_router: ToolRouter<Self>,
}

#[derive(Serialize, Deserialize, JsonSchema)]
pub struct ProcessorEventRequest {
    /// Processor id (razorpay, stripe, cashfree, payu, adyen, paypal, or your own profile's id).
    pub processor: String,
    /// The webhook body as received.
    pub content: String,
}

#[derive(Serialize, Deserialize, JsonSchema)]
pub struct SampleEventRequest {
    pub processor: String,
    /// The event to write in the processor's own shape (kind: captured | failed | refunded | settled).
    pub event: collect::ProcessorEvent,
}

#[derive(Serialize, Deserialize, JsonSchema)]
pub struct SampleEvent {
    pub content: String,
    pub signature: String,
}

#[derive(Serialize, Deserialize, JsonSchema)]
pub struct ProcessorInfo {
    pub id: String,
    pub name: String,
    pub signature: String,
    pub kinds: Vec<String>,
    pub merchant_countries: Vec<String>,
    pub methods: Vec<String>,
    pub settlement: String,
}

#[derive(Serialize, Deserialize, JsonSchema)]
pub struct ProcessorList {
    pub processors: Vec<ProcessorInfo>,
    pub rules_as_of: String,
}

#[derive(Serialize, Deserialize, JsonSchema)]
pub struct Empty {}

#[derive(Serialize, Deserialize, JsonSchema)]
pub struct BuildFileRequest {
    /// Files are written to OUTBOX_DIR/<tenant_id>/.
    pub tenant_id: String,
    /// pain.001 (ISO 20022: SWIFT CBPR+, SEPA and Indian bank host-to-host) or bank_csv (a bank's bulk-upload layout).
    pub format: String,
    pub batch: iso20022::PaymentBatch,
    /// Required for bank_csv.
    #[serde(default)]
    pub layout: Option<bank_csv::UploadLayout>,
    /// Bank or connection name, used in the file name (e.g. hdfc-h2h).
    pub channel: String,
}

#[derive(Serialize, Deserialize, JsonSchema)]
pub struct BuiltFile {
    pub file_name: String,
    /// Where the file was written for the bank channel to pick up (SFTP host-to-host, or upload).
    pub path: String,
    pub payments: usize,
    pub total_cents_by_currency: std::collections::BTreeMap<String, i64>,
    pub content: String,
}

#[derive(Serialize, Deserialize, JsonSchema)]
pub struct StatusRequest {
    /// The pain.002 XML the bank returned.
    pub content: String,
}

#[tool_router(router = tool_router)]
impl Payments {
    fn new(outbox: PathBuf, rules: Arc<routing::Rules>, processors: Arc<Vec<collect::ProcessorProfile>>) -> Self {
        Self { outbox, rules, processors, tool_router: Self::tool_router() }
    }

    #[tool(name = "route_options", description = "Which ways can this payment legally move? For payer country -> payee country, currency and amount: the sanctions regimes that apply (UN, US, EU, UK, ... by party country and currency) and what each says, screening of the counterparty and its bank, and every rail (domestic, SEPA, SWIFT direct, a third-country correspondent, rupee vostro, CIPS, SPFS, card and local collection through processors) with available | needs_review | needs_license | prohibited | unavailable and the reasons. Never offers a route that hides a destination. Pure computation over the rules data.")]
    async fn route_options(&self, Parameters(req): Parameters<routing::RouteRequest>) -> Result<Json<routing::RouteResult>, String> {
        routing::route_options(&self.rules, &req).map(Json)
    }

    #[tool(name = "build_payment_request", description = "Build the ways a customer can pay one invoice, from the open routes (route_options) and the tenant's accounts: UPI intent link and QR, virtual account, bank transfer on the right rail, SEPA, SWIFT, rupee vostro, and card or local collection through connected processors. Every mode quotes the request id and invoice number. Modes that may not be offered are listed with the reason. Pure computation.")]
    async fn build_payment_request(&self, Parameters(req): Parameters<collect::RequestInput>) -> Result<Json<collect::BuiltRequest>, String> {
        collect::build_request(&req, &self.processors).map(Json)
    }

    #[tool(name = "parse_processor_event", description = "Read a payment processor webhook (Razorpay, Stripe, Cashfree, PayU, Adyen, PayPal or a custom profile) into normalized events: captured, failed, refunded, settled, with amounts in minor units, fees, the bank UTR and our request reference. Read-only.")]
    async fn parse_processor_event(&self, Parameters(req): Parameters<ProcessorEventRequest>) -> Result<Json<collect::ParsedEvents>, String> {
        let p = self.processors.iter().find(|p| p.id == req.processor).ok_or_else(|| format!("unknown_processor: {}", req.processor))?;
        collect::parse_events(p, &req.content).map(Json)
    }

    #[tool(name = "sample_processor_event", description = "Write an event in a processor's own webhook shape, for tests and the demo simulator. Returns the body and the signature scheme to sign it with.")]
    async fn sample_processor_event(&self, Parameters(req): Parameters<SampleEventRequest>) -> Result<Json<SampleEvent>, String> {
        let p = self.processors.iter().find(|p| p.id == req.processor).ok_or_else(|| format!("unknown_processor: {}", req.processor))?;
        Ok(Json(SampleEvent { content: collect::sample_event(p, &req.event)?, signature: p.signature.clone() }))
    }

    #[tool(name = "list_processors", description = "The processors this installation can read events from, with the countries they serve and how they settle.")]
    async fn list_processors(&self, Parameters(_req): Parameters<Empty>) -> Result<Json<ProcessorList>, String> {
        let list = self.processors.iter().map(|p| {
            let meta = self.rules.processors.iter().find(|r| r.id == p.id);
            ProcessorInfo { id: p.id.clone(), name: p.name.clone(), signature: p.signature.clone(), kinds: p.kinds.keys().cloned().collect(),
                merchant_countries: meta.map(|m| m.merchant_countries.clone()).unwrap_or_default(), methods: meta.map(|m| m.methods.clone()).unwrap_or_default(),
                settlement: meta.map(|m| m.settlement.clone()).unwrap_or_default() }
        }).collect();
        Ok(Json(ProcessorList { processors: list, rules_as_of: self.rules.as_of.clone() }))
    }

    #[tool(name = "build_payment_file", description = "Build the bank file for an approved AP payment run: ISO 20022 pain.001.001.09 (NEFT, RTGS, IMPS, UPI, SWIFT, SEPA) or a bank's bulk-upload CSV. Validates every IFSC/BIC/IBAN/VPA first, writes the file to the outbox for the bank channel, and returns it. Does not release money: the bank does, on its own approval.")]
    async fn build_payment_file(&self, Parameters(req): Parameters<BuildFileRequest>) -> Result<Json<BuiltFile>, String> {
        for p in &req.batch.payments {
            let c = &p.creditor;
            let check = match (p.rail.as_str(), c.country.as_str()) {
                ("UPI", _) => validate::vpa(c.vpa.as_deref().unwrap_or("")),
                (_, "IN") => validate::ifsc(&c.bank_id),
                _ => validate::bic(&c.bank_id),
            };
            if !check.valid {
                return Err(format!("invalid_bank_id for {}: {} {} ({})", p.end_to_end_id, check.kind, check.value, check.reason.unwrap_or_default()));
            }
            if c.country != "IN" && c.account.len() > 14 && c.account[..2].chars().all(|x| x.is_ascii_alphabetic()) && !validate::iban(&c.account).valid {
                return Err(format!("invalid_iban for {}: {}", p.end_to_end_id, c.account));
            }
        }
        let (content, ext) = match req.format.as_str() {
            "pain.001" => (iso20022::build_pain001(&req.batch)?, "xml"),
            "bank_csv" => (bank_csv::build_upload(req.layout.as_ref().ok_or("layout_required for bank_csv")?, &req.batch)?, "csv"),
            other => return Err(format!("unknown_format: {other} (pain.001, bank_csv)")),
        };
        let safe = |s: &str| s.chars().map(|c| if c.is_ascii_alphanumeric() || c == '-' || c == '_' { c } else { '_' }).collect::<String>();
        let file_name = format!("{}-{}.{}", safe(&req.channel), safe(&req.batch.message_id), ext);
        let dir = tenant_dir(&self.outbox, &req.tenant_id)?;
        std::fs::create_dir_all(&dir).map_err(|e| format!("outbox_unwritable: {e}"))?;
        let path = dir.join(&file_name);
        std::fs::write(&path, &content).map_err(|e| format!("outbox_unwritable: {e}"))?;
        let mut totals = std::collections::BTreeMap::new();
        for p in &req.batch.payments { *totals.entry(p.currency.clone()).or_insert(0) += p.amount_cents; }
        Ok(Json(BuiltFile { file_name, path: path.to_string_lossy().into(), payments: req.batch.payments.len(), total_cents_by_currency: totals, content }))
    }

    #[tool(name = "parse_payment_status", description = "Parse a pain.002 payment status report from the bank: accepted, settled or rejected per payment, with reason codes and the UTR the bank assigned.")]
    async fn parse_payment_status(&self, Parameters(req): Parameters<StatusRequest>) -> Result<Json<iso20022::PaymentStatus>, String> {
        iso20022::parse_pain002(&req.content).map(Json)
    }
}

#[tool_handler(router = self.tool_router)]
impl ServerHandler for Payments {}

// ---------- documents ----------

#[derive(Clone)]
pub struct Documents {
    tool_router: ToolRouter<Self>,
}

#[derive(Serialize, Deserialize, JsonSchema)]
pub struct ComputeRequest {
    pub invoice: gst::InvoiceInput,
}

#[derive(Serialize, Deserialize, JsonSchema)]
pub struct RenderRequest {
    /// invoice | credit_note | debit_note (AR) or payment_advice (AP)
    pub doc_type: String,
    /// Invoice: {"tenant": {...}, "invoice": InvoiceInput}. Payment advice: {"tenant", "vendor", "payment", "lines"}.
    pub data: serde_json::Value,
    /// The tenant's template (Jinja). Omit to use the built-in default.
    #[serde(default)]
    pub template: Option<String>,
}

#[derive(Serialize, Deserialize, JsonSchema)]
pub struct Rendered {
    pub html: String,
    pub used_default_template: bool,
}

#[derive(Serialize, Deserialize, JsonSchema)]
pub struct CheckRequest {
    pub doc_type: String,
    pub template: String,
}

#[derive(Serialize, Deserialize, JsonSchema)]
pub struct CheckResult {
    pub valid: bool,
    pub error: Option<String>,
    pub sample_bytes: usize,
}

#[derive(Serialize, Deserialize, JsonSchema)]
pub struct DocTypeRequest {
    /// invoice | credit_note | debit_note | payment_advice
    pub doc_type: String,
}

#[derive(Serialize, Deserialize, JsonSchema)]
pub struct DefaultTemplate {
    pub doc_type: String,
    pub template: String,
}

#[tool_router(router = tool_router)]
impl Documents {
    fn new() -> Self {
        Self { tool_router: Self::tool_router() }
    }

    #[tool(name = "compute_invoice", description = "Compute an invoice deterministically in minor units: line values, discounts, GST (CGST+SGST within a state, IGST across states, none on exports) or VAT, round-off, amount in words, the UPI pay link, and the GST e-invoice JSON (IRP schema 1.1) for B2B invoices.")]
    async fn compute_invoice(&self, Parameters(req): Parameters<ComputeRequest>) -> Result<Json<gst::InvoiceComputed>, String> {
        gst::compute(&req.invoice).map(Json)
    }

    #[tool(name = "render_document", description = "Render an invoice, credit note, debit note or AP payment advice to HTML with the tenant's own template (or the default). Amounts are computed before rendering, so a template can change the look but never the numbers.")]
    async fn render_document(&self, Parameters(req): Parameters<RenderRequest>) -> Result<Json<Rendered>, String> {
        let default = req.template.is_none();
        let t = match &req.template {
            Some(t) => t.clone(),
            None => documents::default_template(&req.doc_type).ok_or(format!("unknown_doc_type: {}", req.doc_type))?.to_string(),
        };
        documents::render(&t, &req.doc_type, &req.data).map(|html| Json(Rendered { html, used_default_template: default }))
    }

    #[tool(name = "get_default_template", description = "The built-in template for a document type: the starting point for a tenant's own version.")]
    async fn get_default_template(&self, Parameters(req): Parameters<DocTypeRequest>) -> Result<Json<DefaultTemplate>, String> {
        let t = documents::default_template(&req.doc_type).ok_or(format!("unknown_doc_type: {}", req.doc_type))?;
        Ok(Json(DefaultTemplate { doc_type: req.doc_type, template: t.to_string() }))
    }

    #[tool(name = "check_template", description = "Check a tenant template before it is activated: it must parse and render the sample document for its type.")]
    async fn check_template(&self, Parameters(req): Parameters<CheckRequest>) -> Result<Json<CheckResult>, String> {
        Ok(Json(match documents::check(&req.template, &req.doc_type) {
            Ok(n) => CheckResult { valid: true, error: None, sample_bytes: n },
            Err(e) => CheckResult { valid: false, error: Some(e), sample_bytes: 0 },
        }))
    }
}

#[tool_handler(router = self.tool_router)]
impl ServerHandler for Documents {}

// ---------- scoring ----------

#[derive(Clone)]
pub struct Scoring {
    tool_router: ToolRouter<Self>,
}

#[derive(Serialize, Deserialize, JsonSchema)]
pub struct ScoreRequest {
    pub customers: Vec<risk::CustomerFeatures>,
}

#[derive(Serialize, Deserialize, JsonSchema)]
pub struct ScoreResult {
    pub results: Vec<risk::Health>,
}

#[derive(Serialize, Deserialize, JsonSchema)]
pub struct AssessRequest {
    pub customer: risk::CustomerFeatures,
    pub order_cents: i64,
}

#[derive(Serialize, Deserialize, JsonSchema)]
pub struct MatchRequest {
    pub amount_cents: i64,
    /// Remittance lines from get_remittance; empty if none was sent.
    #[serde(default)]
    pub remittance_lines: Vec<edi820::RemittanceLine>,
    pub open_items: Vec<matcher::OpenItem>,
    /// Currency, narration, bank charges and the customer's TDS rates.
    #[serde(default)]
    pub context: matcher::PaymentContext,
}

#[tool_router(router = tool_router)]
impl Scoring {
    fn new() -> Self {
        Self { tool_router: Self::tool_router() }
    }

    #[tool(name = "score_customers", description = "Churn risk and credit (payment) risk for a batch of customers, from ledger features (erp-ar get_customer_features). Each score comes with the signals behind it and recommended actions. Pure computation.")]
    async fn score_customers(&self, Parameters(req): Parameters<ScoreRequest>) -> Result<Json<ScoreResult>, String> {
        Ok(Json(ScoreResult { results: req.customers.iter().map(risk::health).collect() }))
    }

    #[tool(name = "assess_order", description = "Decide on a customer's next order: approve, approve_with_conditions, hold or prepay, with the exposure after the order against the credit limit, the reasons and the conditions. Pure computation.")]
    async fn assess_order(&self, Parameters(req): Parameters<AssessRequest>) -> Result<Json<risk::OrderDecision>, String> {
        if req.order_cents <= 0 {
            return Err("invalid_amount: order_cents must be positive".into());
        }
        Ok(Json(risk::assess_order(&req.customer, req.order_cents)))
    }

    #[tool(name = "match_payment", description = "Deterministically match one payment to open invoices: decompose short-pays into deductions, TDS and bank charges, use invoice numbers quoted in the bank narration, fix transposed invoice numbers, classify the exception and return a confidence.")]
    async fn match_payment(&self, Parameters(req): Parameters<MatchRequest>) -> Result<Json<matcher::MatchResult>, String> {
        if req.amount_cents <= 0 {
            return Err("invalid_amount: amount_cents must be positive".into());
        }
        Ok(Json(matcher::match_payment_ctx(req.amount_cents, &req.remittance_lines, &req.open_items, &req.context)))
    }

    #[tool(name = "forecast_receipts", description = "Weekly cash-receipts forecast (default 13 weeks) with 20 equally likely pay dates per open invoice from how the customer's past invoices landed (last 60, shrunk toward the overall pattern), product-line lateness, dispute delay, promises weighted by the customer's keep rate, short-payment rate and a default allowance from the credit-risk score, plus each product line's billing run-rate. Also returns each invoice's expected pay date. Pure computation.")]
    async fn forecast_receipts(&self, Parameters(req): Parameters<forecast::ForecastRequest>) -> Result<Json<forecast::ForecastResult>, String> {
        forecast::forecast(&req).map(Json)
    }

    #[tool(name = "rank_candidates", description = "Score candidate invoice sets (single invoices and sets of up to three of the customer's open items near the amount) for one payment with the calibrated gradient-boosted match ranker. Returns the best candidates with the probability that each is what the customer paid, and the threshold at or above which the best may be proposed. Pure computation; it proposes, it never posts.")]
    async fn rank_candidates(&self, Parameters(req): Parameters<ranker::RankRequest>) -> Result<Json<ranker::RankResult>, String> {
        if req.amount_cents <= 0 { return Err("invalid_amount: amount_cents must be positive".into()); }
        if req.open_items.len() > 400 { return Err("too_many_items: at most 400 open items".into()); }
        Ok(Json(ranker::rank(&RANKER, &req)))
    }
}

static RANKER: std::sync::LazyLock<ranker::Model> = std::sync::LazyLock::new(ranker::shipped);

#[tool_handler(router = self.tool_router)]
impl ServerHandler for Scoring {}

// ---------- main ----------

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    // offline training of the match ranker: compute-mcp train-ranker [payments] [seed] [rounds] [out]
    let args: Vec<String> = std::env::args().collect();
    if args.get(1).map(String::as_str) == Some("train-ranker") {
        let n = args.get(2).and_then(|s| s.parse().ok()).unwrap_or(20000);
        let seed = args.get(3).and_then(|s| s.parse().ok()).unwrap_or(7);
        let rounds = args.get(4).and_then(|s| s.parse().ok()).unwrap_or(120);
        let out = args.get(5).cloned().unwrap_or_else(|| "models/ranker.json".into());
        let m = ranker::train(n, seed, rounds);
        std::fs::write(&out, serde_json::to_string(&m)?)?;
        println!("{}", serde_json::to_string_pretty(&m.metrics)?);
        println!("proposal threshold {:.2}; model written to {out}", m.proposal_threshold);
        return Ok(());
    }
    let server = std::env::var("SERVER").unwrap_or_else(|_| "bank-remittance".into());
    let port = std::env::var("PORT").unwrap_or_else(|_| "8000".into());
    let hosts: Vec<String> = std::env::var("ALLOWED_HOSTS")
        .unwrap_or_else(|_| "localhost,127.0.0.1".into())
        .split(',')
        .map(|s| s.trim().to_string())
        .collect();
    let mut config = StreamableHttpServerConfig::default().with_allowed_hosts(hosts);
    config.json_response = true;
    let sessions = Arc::new(LocalSessionManager::default());

    let router = match server.as_str() {
        "bank-remittance" => {
            let inbox = PathBuf::from(std::env::var("INBOX_DIR").unwrap_or_else(|_| "/data/inbox".into()));
            let profiles = PathBuf::from(std::env::var("PROFILES_DIR").unwrap_or_else(|_| "/config/bank-profiles".into()));
            let events = PathBuf::from(std::env::var("EVENT_PROFILES_DIR").unwrap_or_else(|_| "/config/event-profiles".into()));
            let svc = StreamableHttpService::new(move || Ok(BankRemittance::new(inbox.clone(), profiles.clone(), events.clone())), sessions, config);
            axum::Router::new().nest_service("/mcp", svc)
        }
        "payments" => {
            let outbox = PathBuf::from(std::env::var("OUTBOX_DIR").unwrap_or_else(|_| "/data/outbox".into()));
            let rules_dir = std::env::var("CORRIDORS_DIR").ok().map(PathBuf::from);
            let rules = Arc::new(routing::Rules::load(rules_dir.as_deref()).map_err(|e| anyhow::anyhow!(e))?);
            let procs_dir = std::env::var("PROCESSOR_PROFILES_DIR").ok().map(PathBuf::from);
            let processors = Arc::new(collect::load_profiles(procs_dir.as_deref()));
            eprintln!("corridor rules as of {}; {} processor profiles", rules.as_of, processors.len());
            let svc = StreamableHttpService::new(move || Ok(Payments::new(outbox.clone(), rules.clone(), processors.clone())), sessions, config);
            axum::Router::new().nest_service("/mcp", svc)
        }
        "documents" => {
            let svc = StreamableHttpService::new(|| Ok(Documents::new()), sessions, config);
            axum::Router::new().nest_service("/mcp", svc)
        }
        "scoring" => {
            let svc = StreamableHttpService::new(|| Ok(Scoring::new()), sessions, config);
            axum::Router::new().nest_service("/mcp", svc)
        }
        other => anyhow::bail!("unknown SERVER {other}"),
    }
    .route("/health", axum::routing::get(|| async { "ok" }));

    let addr = format!("0.0.0.0:{port}");
    eprintln!("{server} MCP server listening on {addr}/mcp");
    let listener = tokio::net::TcpListener::bind(addr).await?;
    axum::serve(listener, router).await?;
    Ok(())
}
