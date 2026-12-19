//! `i2c`: the command line for the I2C console API.
//!
//! It talks to the same HTTP API as the web console (through the console at :3000 by default, which forwards /api),
//! so every action still runs the agents through the MCP gateway with the same approvals and audit trail.

mod fmt;

use clap::{Args, Parser, Subcommand};
use fmt::{money, short_money, table, Align::*};
use serde_json::{Value, json};
use std::process::ExitCode;
use std::time::Duration;

#[derive(Parser)]
#[command(name = "i2c", version, about = "Run and inspect the I2C agents from a terminal", propagate_version = true)]
struct Cli {
    /// Console or API address. The console forwards /api to the API service.
    #[arg(long, global = true, env = "I2C_URL", default_value = "http://localhost:3000")]
    url: String,
    /// Tenant id for tenant commands (e.g. acme-in)
    #[arg(short, long, global = true, env = "I2C_TENANT")]
    tenant: Option<String>,
    /// Admin token (ADMIN_TOKEN on the API service), for `i2c admin ...`
    #[arg(long, global = true, env = "I2C_ADMIN_TOKEN", hide_env_values = true)]
    admin_token: Option<String>,
    /// Print the raw JSON the API returned instead of a table
    #[arg(long, global = true)]
    json: bool,
    #[command(subcommand)]
    cmd: Cmd,
}

#[derive(Subcommand)]
enum Cmd {
    /// List tenants (companies)
    Tenants,
    /// One tenant's totals: receipts, receivables, payables
    Summary,
    /// What needs a person now, most critical first
    Attention {
        /// Only this kind (e.g. receipt_approval, order_held, overdue_60)
        #[arg(long)]
        kind: Option<String>,
        #[arg(long, default_value_t = 30)]
        limit: usize,
    },
    /// Customers with churn and credit risk
    Customers(CustomerQuery),
    /// One customer: risk reasons, suggested actions, open invoices, orders
    Customer { id: String },
    /// Would a new order for this customer be approved? Amount like 500000, 5,00,000, 5L, 2.5Cr, 250k, 1.2M
    CheckOrder { customer: String, amount: String },
    /// Sales orders and their credit decisions
    Orders {
        /// pending, approved, approved_with_conditions, held, prepay_requested
        #[arg(long)]
        status: Option<String>,
        #[arg(long, default_value_t = 50)]
        limit: usize,
    },
    /// Overrule the credit decision on an order (recorded with your name)
    Override {
        order: String,
        #[arg(long, value_parser = ["approved", "approved_with_conditions", "held", "prepay_requested"])]
        to: String,
        /// Who is deciding
        #[arg(long, default_value = "", hide = true)]
        by: String,
    },
    /// Score every customer for churn and credit risk (credit-risk agent)
    Score,
    /// Decide all pending orders (credit-risk agent)
    DecideOrders,
    /// Cash application: match bank receipts to invoices (cash-application agent)
    #[command(subcommand)]
    Cash(CashCmd),
    /// Receipts (cash application cases)
    Receipts {
        /// awaiting_approval, needs_review, posted ...
        #[arg(long)]
        status: Option<String>,
    },
    /// One receipt: how it was matched and why
    Receipt { case_id: String },
    /// Approve a receipt held for approval
    Approve {
        case_id: String,
        #[arg(long, default_value = "", hide = true)]
        by: String,
    },
    /// Confirm a suggested match (auto mode off) so it posts
    Confirm {
        case_id: String,
        #[arg(long, default_value = "", hide = true)]
        by: String,
    },
    /// Payments detected by themselves (webhooks, SWIFT, inbox drops, uploads), counted once across sources
    Payments {
        #[arg(long, default_value_t = 50)]
        limit: usize,
    },
    /// Show or change auto mode: auto-post on/off, confidence threshold, inbox watching (changes are audited)
    Automode {
        #[arg(long, value_parser = ["on", "off"])]
        auto: Option<String>,
        /// 0.50 to 1.00
        #[arg(long)]
        threshold: Option<f64>,
        #[arg(long, value_parser = ["on", "off"])]
        watch: Option<String>,
        /// Legacy flag, identity is taken from the workspace key
        #[arg(long)]
        by: Option<String>,
    },
    /// Where payments come in from: webhook channels and their endpoints
    Channels,
    /// The tenant's audit trail, newest last
    Audit {
        /// Only this payment reference, case or channel
        #[arg(long)]
        subject: Option<String>,
        /// Actions starting with this (e.g. cash., intake., settings.)
        #[arg(long)]
        action: Option<String>,
        #[arg(long, default_value_t = 40)]
        limit: usize,
    },
    /// Invoices
    Invoices {
        #[arg(long, value_parser = ["open", "overdue", "paid"])]
        status: Option<String>,
        /// Invoice id, customer id or name
        #[arg(long)]
        search: Option<String>,
        #[arg(long, default_value_t = 50)]
        limit: usize,
    },
    /// Bank files in the tenant's inbox
    #[command(subcommand)]
    Bank(BankCmd),
    /// Accounts payable: bills and payment runs
    #[command(subcommand)]
    Payables(PayCmd),
    /// Set up a new company: tenant, bank accounts, CSV imports
    #[command(subcommand)]
    Onboard(OnboardCmd),
    /// Cross-tenant admin: health, audit trail, policy, approvals, synthetic data
    #[command(subcommand)]
    Admin(AdminCmd),
    /// Payment requests: ask a customer to pay an invoice every way open to them, and follow payment and settlement
    Requests,
    /// One payment request: create, show, clear (compliance), cancel, simulate a processor event (demo)
    #[command(subcommand)]
    Request(RequestCmd),
    /// Which ways can a payment legally move between two countries? Sanctions regimes, screening, every rail
    Route {
        /// Payer's country (ISO two letters, e.g. US)
        #[arg(long)]
        from: String,
        /// Payee's country (e.g. RU)
        #[arg(long)]
        to: String,
        #[arg(long)]
        currency: String,
        /// 5000, 5,00,000, 5L, 250k ...
        #[arg(long)]
        amount: String,
        #[arg(long, default_value = "pay", value_parser = ["pay", "collect"])]
        direction: String,
        /// Counterparty's legal name, to screen
        #[arg(long)]
        name: Option<String>,
        /// Counterparty's bank BIC, to screen and check reachability
        #[arg(long)]
        bank_id: Option<String>,
        /// Region inside the country when it matters (crimea, donetsk, luhansk, zaporizhzhia, kherson)
        #[arg(long)]
        region: Option<String>,
        /// goods, services, humanitarian, medicine, agriculture, food, telecom, personal_remittance ...
        #[arg(long)]
        purpose: Option<String>,
        /// A license you hold (e.g. an OFAC specific license number)
        #[arg(long)]
        license: Option<String>,
    },
    /// Compliance sign-off for a vendor whose route needs review or a license (prohibited routes cannot be cleared)
    RouteClear {
        #[arg(long)]
        vendor: String,
        #[arg(long, default_value = "", hide = true)]
        by: String,
        /// What was checked: screening result, license number, purpose
        #[arg(long)]
        note: String,
        #[arg(long, default_value_t = 90)]
        days: i32,
    },
    /// Settle an invoice with a payment that came in another way (cheque, cash, a transfer, netting)
    Settle {
        invoice: String,
        #[arg(long)]
        amount: String,
        #[arg(long, value_parser = ["cheque", "cash", "bank_transfer", "demand_draft", "netting", "other"])]
        method: String,
        /// Cheque number, receipt number or bank reference
        #[arg(long)]
        reference: String,
        #[arg(long, default_value = "", hide = true)]
        by: String,
    },
    /// Call any API path, e.g. `i2c api GET /t/acme-in/summary`
    Api {
        method: String,
        path: String,
        /// JSON body
        #[arg(long)]
        data: Option<String>,
    },
}

#[derive(Args)]
struct CustomerQuery {
    #[arg(long, value_parser = ["high", "medium", "low"])]
    churn: Option<String>,
    #[arg(long, value_parser = ["high", "medium", "low"])]
    credit: Option<String>,
    #[arg(long, default_value = "churn", value_parser = ["churn", "credit", "revenue", "exposure", "name"])]
    sort: String,
    /// Name, id or city
    #[arg(long)]
    search: Option<String>,
    #[arg(long, default_value_t = 30)]
    limit: usize,
    #[arg(long, default_value_t = 0)]
    offset: usize,
}

#[derive(Subcommand)]
enum CashCmd {
    /// Read new bank files and apply the cash
    Run,
    /// Post receipts that have since been approved
    Resume,
}

#[derive(Subcommand)]
enum BankCmd {
    /// List bank files
    List,
    /// Upload a bank file (camt.053/054, MT940/942, BAI2, EDI 820, UPI JSON, bank CSV)
    Upload { file: String },
}

#[derive(Subcommand)]
enum PayCmd {
    /// Bills from vendors
    Bills,
    /// Payment runs and their payments
    Runs,
    /// Propose a payment run for bills due by a date
    Propose {
        /// Include bills due on or before (YYYY-MM-DD)
        #[arg(long)]
        as_of: String,
        /// Payment date at the bank (YYYY-MM-DD)
        #[arg(long)]
        execution_date: String,
    },
    /// Approve a proposed payment run
    Approve {
        run_id: String,
        #[arg(long, default_value = "", hide = true)]
        by: String,
    },
    /// Build bank payment files for approved runs
    Release {
        #[arg(long)]
        execution_date: String,
    },
}

#[derive(Subcommand)]
enum RequestCmd {
    /// Ask the customer to pay an invoice (all open modes unless --modes)
    Create {
        invoice: String,
        #[arg(long, default_value = "", hide = true)]
        by: String,
        /// Comma-separated: UPI,VA,BANK_TRANSFER,SEPA,SWIFT,SRVA,CIPS,CARD,LOCAL_COLLECTION
        #[arg(long, value_delimiter = ',')]
        modes: Vec<String>,
        #[arg(long)]
        days: Option<i32>,
        #[arg(long)]
        purpose: Option<String>,
        #[arg(long)]
        license: Option<String>,
    },
    /// Modes, payment and settlement status, processor payments, payouts and the timeline
    Show { request_id: String },
    /// Compliance clears a request that needed review
    Clear {
        request_id: String,
        #[arg(long, default_value = "", hide = true)]
        by: String,
        #[arg(long)]
        note: String,
    },
    Cancel {
        request_id: String,
        #[arg(long, default_value = "", hide = true)]
        by: String,
        #[arg(long)]
        note: Option<String>,
    },
    /// Demo: send what the processor would (captured, failed, refunded, settled) or the payout's bank credit (bank_credit)
    Simulate {
        request_id: String,
        #[arg(long)]
        processor: String,
        #[arg(long, value_parser = ["captured", "failed", "refunded", "settled", "bank_credit"])]
        kind: String,
    },
}

#[derive(Subcommand)]
enum OnboardCmd {
    /// Where onboarding stands for the tenant
    Status,
    /// Create the tenant (company)
    CreateTenant {
        /// lowercase id, e.g. kirti-foods
        #[arg(long)]
        id: String,
        #[arg(long)]
        name: String,
        #[arg(long, default_value = "IN")]
        country: String,
        #[arg(long, default_value = "INR")]
        currency: String,
        #[arg(long)]
        gstin: Option<String>,
        #[arg(long)]
        pan: Option<String>,
        #[arg(long)]
        address: String,
        #[arg(long)]
        city: String,
        #[arg(long)]
        pin: String,
        /// GST state code, e.g. 27
        #[arg(long)]
        state_code: Option<String>,
        #[arg(long)]
        upi_vpa: Option<String>,
        #[arg(long, default_value = "Payment due within 30 days of invoice date.")]
        terms: String,
    },
    /// Add a bank account
    AddBank {
        /// short id, e.g. hdfc-main
        #[arg(long)]
        account_id: String,
        #[arg(long)]
        bank: String,
        #[arg(long)]
        account_no: String,
        /// IFSC or BIC
        #[arg(long)]
        bank_id: String,
        #[arg(long, default_value = "INR")]
        currency: String,
        #[arg(long, default_value = "upload", value_parser = ["h2h_sftp", "bank_api", "swift_service_bureau", "upload", "account_aggregator"])]
        channel: String,
        /// Use this account for vendor payments
        #[arg(long)]
        default_for_payments: bool,
    },
    /// Import a CSV: customers, invoices, vendors or bills. Nothing is imported if any row has a problem.
    Import {
        #[arg(value_parser = ["customers", "invoices", "vendors", "bills"])]
        kind: String,
        file: String,
    },
}

#[derive(Subcommand)]
enum AdminCmd {
    /// Every tenant at a glance
    Tenants,
    /// Service health; exits with 3 if anything is down
    Health,
    /// Approval thresholds and what each agent may call
    Policy,
    /// Audit trail of agent tool calls, newest first
    Trace {
        #[arg(long)]
        agent: Option<String>,
        #[arg(long)]
        tool: Option<String>,
        #[arg(long)]
        run: Option<String>,
        /// allowed or blocked
        #[arg(long)]
        decision: Option<String>,
        /// Only blocked, held or failed calls
        #[arg(long)]
        problems: bool,
        #[arg(long, default_value_t = 50)]
        limit: usize,
        /// Show tool arguments
        #[arg(long)]
        args: bool,
    },
    /// Calls per agent and tenant
    Activity {
        #[arg(long, default_value_t = 24)]
        hours: u32,
    },
    /// Who approved what
    Approvals,
    /// Generate a synthetic tenant (id must start with synth-; it is replaced wholesale)
    Synth {
        #[arg(long)]
        tenant: String,
        #[arg(long, default_value_t = 2000)]
        customers: u32,
        #[arg(long, default_value_t = 24)]
        months: u32,
        #[arg(long, default_value_t = 1500)]
        receipts: u32,
        #[arg(long, default_value_t = 42)]
        seed: u64,
    },
}

struct ApiError {
    status: u16,
    code: String,
    message: String,
}

struct Client {
    agent: ureq::Agent,
    base: String,
    admin_token: Option<String>,
}

impl Client {
    fn new(url: &str, admin_token: Option<String>) -> Self {
        let mut base = url.trim_end_matches('/').to_string();
        if !base.ends_with("/api") {
            base.push_str("/api");
        }
        let local = ["//localhost", "//127.0.0.1", "//[::1]"].iter().any(|h| base.contains(h));
        let mut cfg = ureq::Agent::config_builder()
            .http_status_as_error(false)
            // agent runs and large synthetic tenants can take minutes
            .timeout_global(Some(Duration::from_secs(600)));
        if local {
            cfg = cfg.proxy(None);
        }
        Client { agent: cfg.build().into(), base, admin_token }
    }

    fn call(&self, method: &str, path: &str, body: Option<Value>) -> Result<Value, ApiError> {
        let url = format!("{}{}", self.base, path);
        let workspace_key = std::env::var("I2C_KEY").ok().filter(|k| !k.is_empty() && !path.starts_with("/admin/"));
        let token = if path.starts_with("/admin/") { self.admin_token.clone() } else { None };
        let unreachable = |e: ureq::Error| ApiError { status: 0, code: "unreachable".into(), message: format!("cannot reach {}: {e}", self.base) };
        let res = match method {
            "GET" | "DELETE" => {
                let mut r = if method == "GET" { self.agent.get(&url) } else { self.agent.delete(&url) };
                r = r.header("Accept", "application/json");
                if let Some(key) = &workspace_key {
                    r = r.header("Authorization", format!("Bearer {key}"));
                }
                if let Some(t) = &token {
                    r = r.header("X-Admin-Token", t);
                }
                r.call()
            }
            _ => {
                let mut r = match method {
                    "PUT" => self.agent.put(&url),
                    _ => self.agent.post(&url),
                };
                r = r.header("Accept", "application/json");
                if let Some(key) = &workspace_key {
                    r = r.header("Authorization", format!("Bearer {key}"));
                }
                if let Some(t) = &token {
                    r = r.header("X-Admin-Token", t);
                }
                match body {
                    Some(b) => r.send_json(b),
                    None => r.header("Content-Type", "application/json").send("{}"),
                }
            }
        }
        .map_err(unreachable)?;
        let status = res.status().as_u16();
        let text = res.into_body().with_config().limit(256 * 1024 * 1024).read_to_string().map_err(unreachable)?;
        let v: Value = serde_json::from_str(&text).unwrap_or(Value::String(text.clone()));
        if (200..300).contains(&status) {
            Ok(v)
        } else {
            Err(ApiError {
                status,
                code: v.get("error").and_then(Value::as_str).unwrap_or("http_error").to_string(),
                message: v.get("message").and_then(Value::as_str).map(str::to_string).unwrap_or_else(|| text.chars().take(300).collect()),
            })
        }
    }
    fn get(&self, path: &str) -> Result<Value, ApiError> {
        self.call("GET", path, None)
    }
    fn post(&self, path: &str, body: Value) -> Result<Value, ApiError> {
        self.call("POST", path, Some(body))
    }
    fn post_empty(&self, path: &str) -> Result<Value, ApiError> {
        self.call("POST", path, None)
    }
}

/// What a command produced: printed, and the process exit code.
enum Out {
    Done,
    Exit(u8),
}

fn main() -> ExitCode {
    let cli = Cli::parse();
    let client = Client::new(&cli.url, cli.admin_token.clone());
    match run(&cli, &client) {
        Ok(Out::Done) => ExitCode::SUCCESS,
        Ok(Out::Exit(c)) => ExitCode::from(c),
        Err(e) => {
            let hint = match (e.status, e.code.as_str()) {
                (0, _) => " (is the stack up? `docker compose up -d`, or pass --url)".to_string(),
                (_, "admin_token") => " (pass --admin-token or set I2C_ADMIN_TOKEN)".to_string(),
                (_, "admin_disabled") => " (set ADMIN_TOKEN on the api service)".to_string(),
                _ => String::new(),
            };
            eprintln!("error: {} [{}{}]{}", e.message, e.code, if e.status >= 100 { format!(", HTTP {}", e.status) } else { String::new() }, hint);
            // 2: the command line itself was wrong; 1: the API refused or could not be reached
            ExitCode::from(if e.status == 2 { 2 } else { 1 })
        }
    }
}

fn enc(s: &str) -> String {
    let mut out = String::new();
    for b in s.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => out.push(b as char),
            _ => out.push_str(&format!("%{b:02X}")),
        }
    }
    out
}

fn query(pairs: &[(&str, Option<String>)]) -> String {
    let parts: Vec<String> = pairs.iter().filter_map(|(k, v)| v.as_ref().filter(|v| !v.is_empty()).map(|v| format!("{k}={}", enc(v)))).collect();
    if parts.is_empty() { String::new() } else { format!("?{}", parts.join("&")) }
}

// ---- reading JSON loosely (upickle writes very large Longs as strings) ----
fn s<'a>(v: &'a Value, k: &str) -> &'a str {
    v.get(k).and_then(Value::as_str).unwrap_or("")
}
fn n(v: &Value, k: &str) -> i64 {
    match v.get(k) {
        Some(Value::Number(x)) => x.as_i64().unwrap_or_else(|| x.as_f64().unwrap_or(0.0) as i64),
        Some(Value::String(x)) => x.parse().unwrap_or(0),
        _ => 0,
    }
}
fn f(v: &Value, k: &str) -> Option<f64> {
    v.get(k).and_then(Value::as_f64)
}
fn arr<'a>(v: &'a Value, k: &str) -> &'a [Value] {
    v.get(k).and_then(Value::as_array).map(Vec::as_slice).unwrap_or(&[])
}
fn items(v: &Value) -> &[Value] {
    v.as_array().map(Vec::as_slice).unwrap_or(&[])
}
fn amounts(v: &Value, k: &str) -> String {
    let a: Vec<String> = arr(v, k).iter().map(|a| short_money(n(a, "cents"), s(a, "currency"))).collect();
    if a.is_empty() { "-".into() } else { a.join(" + ") }
}
fn count(v: &Value, k: &str, status: &str) -> i64 {
    arr(v, k).iter().find(|x| s(x, "status") == status).map(|x| n(x, "n")).unwrap_or(0)
}
fn band(v: &Value, k: &str, score: &str) -> String {
    match (v.get(k).and_then(Value::as_str), f(v, score)) {
        (Some(b), Some(x)) => format!("{b} {x:.2}"),
        (Some(b), None) => b.to_string(),
        _ => "-".into(),
    }
}
fn label(s: &str) -> String {
    s.replace('_', " ")
}

/// Amounts typed by people: 500000, 5,00,000, 5L, 2.5Cr, 250k, 1.2M. Returns cents.
fn parse_amount(raw: &str) -> Option<i64> {
    let t = raw.trim().replace([',', '_', ' ', '₹', '$', '€', '£'], "").to_lowercase();
    let (num, mul) = [("crore", 1e7), ("cr", 1e7), ("lakh", 1e5), ("lac", 1e5), ("l", 1e5), ("k", 1e3), ("m", 1e6), ("b", 1e9)]
        .iter()
        .find_map(|(suf, m)| t.strip_suffix(suf).map(|n| (n.to_string(), *m)))
        .unwrap_or((t.clone(), 1.0));
    let x: f64 = num.parse().ok()?;
    if !(x.is_finite()) || x <= 0.0 { return None; }
    Some((x * mul * 100.0).round() as i64)
}

fn print_action(v: &Value) -> Out {
    for line in arr(v, "log") {
        println!("{}", line.as_str().unwrap_or(""));
    }
    if v.get("ok").and_then(Value::as_bool) == Some(false) {
        eprintln!("stopped: {}", s(v, "error"));
        return Out::Exit(1);
    }
    Out::Done
}

fn tenant(cli: &Cli) -> Result<String, ApiError> {
    cli.tenant.clone().ok_or(ApiError { status: 2, code: "tenant_required".into(), message: "pass --tenant <id> or set I2C_TENANT (see `i2c tenants`)".into() })
}

fn run(cli: &Cli, c: &Client) -> Result<Out, ApiError> {
    let json_out = |v: &Value| {
        println!("{}", serde_json::to_string_pretty(v).unwrap_or_default());
        Out::Done
    };
    let t = || tenant(cli);
    let tp = |rest: &str| -> Result<String, ApiError> { Ok(format!("/t/{}{}", enc(&t()?), rest)) };

    match &cli.cmd {
        Cmd::Tenants => {
            let v = c.get("/tenants")?;
            if cli.json { return Ok(json_out(&v)); }
            let rows = items(&v).iter().map(|x| vec![s(x, "id").into(), s(x, "name").into(), s(x, "country").into(), s(x, "baseCurrency").into(), s(x, "gstin").into()]).collect();
            table(&[("ID", L), ("NAME", L), ("COUNTRY", L), ("CURRENCY", L), ("GSTIN", L)], rows);
        }
        Cmd::Summary => {
            let v = c.get(&tp("/summary")?)?;
            if cli.json { return Ok(json_out(&v)); }
            let tn = &v["tenant"];
            println!("{} ({}, {} {})", s(tn, "name"), s(tn, "id"), s(tn, "country"), s(tn, "baseCurrency"));
            let lines = [
                ("Customers", n(&v, "customers").to_string()),
                ("Open receivables", amounts(&v, "openReceivables")),
                ("Received", amounts(&v, "receivedByCurrency")),
                ("Deductions open", amounts(&v, "deductionsOpen")),
                ("TDS receivable", amounts(&v, "tdsReceivable")),
                ("Receipts", arr(&v, "receipts").iter().map(|r| format!("{} {}", n(r, "n"), label(s(r, "status")))).collect::<Vec<_>>().join(", ")),
                ("Open payables", amounts(&v, "payablesOpen")),
                ("Bills due", n(&v, "billsDue").to_string()),
                ("Payment runs", arr(&v, "paymentRuns").iter().map(|r| format!("{} {}", n(r, "n"), label(s(r, "status")))).collect::<Vec<_>>().join(", ")),
                ("Bank files", n(&v, "bankFiles").to_string()),
            ];
            for (k, val) in lines {
                println!("  {k:<18} {}", if val.is_empty() { "-".into() } else { val });
            }
        }
        Cmd::Attention { kind, limit } => {
            let v = c.get(&tp("/attention")?)?;
            if cli.json { return Ok(json_out(&v)); }
            println!("As of {}{}", s(&v, "asOf"), v.get("scoredAt").and_then(Value::as_str).map(|d| format!(", risk scored {d}")).unwrap_or_else(|| ", risk not scored yet".into()));
            let groups = arr(&v, "groups").iter().map(|g| vec![s(g, "severity").into(), s(g, "label").into(), n(g, "count").to_string(), amounts(g, "amounts"), s(g, "kind").into()]).collect();
            table(&[("SEVERITY", L), ("WHAT", L), ("COUNT", R), ("AMOUNT", R), ("KIND", L)], groups);
            println!();
            let rows = arr(&v, "items").iter().filter(|i| kind.as_deref().is_none_or(|k| s(i, "kind") == k)).take(*limit)
                .map(|i| {
                    let amt = n(i, "amountCents");
                    vec![s(i, "severity").into(), s(i, "title").into(), s(i, "detail").into(),
                         if amt > 0 { short_money(amt, i.get("currency").and_then(Value::as_str).unwrap_or("")) } else { String::new() },
                         i.get("ageDays").and_then(Value::as_i64).map(|d| format!("{d}d")).unwrap_or_default()]
                }).collect();
            table(&[("SEVERITY", L), ("ITEM", L), ("DETAIL", L), ("AMOUNT", R), ("AGE", R)], rows);
        }
        Cmd::Customers(q) => {
            let path = tp("/customers")? + &query(&[("churn", q.churn.clone()), ("credit", q.credit.clone()), ("sort", Some(q.sort.clone())), ("q", q.search.clone()),
                ("limit", Some(q.limit.to_string())), ("offset", Some(q.offset.to_string()))]);
            let v = c.get(&path)?;
            if cli.json { return Ok(json_out(&v)); }
            let rows: Vec<Vec<String>> = arr(&v, "rows").iter().map(|r| {
                let cur = s(r, "currency");
                let limit = r.get("creditLimitCents").filter(|x| !x.is_null()).map(|_| format!(" / {}", short_money(n(r, "creditLimitCents"), cur))).unwrap_or_default();
                vec![s(r, "customerId").into(), s(r, "name").into(), s(r, "city").into(), band(r, "churnBand", "churnScore"), band(r, "creditBand", "creditScore"),
                     short_money(n(r, "revenue12mCents"), cur), format!("{}{limit}", short_money(n(r, "exposureCents"), cur)), s(r, "topSignal").into()]
            }).collect();
            let shown = rows.len();
            table(&[("ID", L), ("NAME", L), ("CITY", L), ("CHURN", L), ("CREDIT", L), ("12M REVENUE", R), ("EXPOSURE / LIMIT", R), ("MAIN REASON", L)], rows);
            println!("{}-{} of {} · revenue at risk (high churn): {}{}", q.offset + usize::from(shown > 0), q.offset + shown, n(&v, "total"), amounts(&v, "revenueAtRisk"),
                v.get("scoredAt").and_then(Value::as_str).map(|d| format!(" · scored {d}")).unwrap_or_else(|| " · not scored yet: run `i2c score`".into()));
        }
        Cmd::Customer { id } => {
            let v = c.get(&tp(&format!("/customers/{}", enc(id)))?)?;
            if cli.json { return Ok(json_out(&v)); }
            let r = &v["row"];
            let cur = s(r, "currency");
            println!("{} ({}) {} {}", s(r, "name"), s(r, "customerId"), s(r, "city"), r.get("segment").and_then(Value::as_str).map(label).unwrap_or_default());
            println!("  Churn risk   {}", band(r, "churnBand", "churnScore"));
            println!("  Credit risk  {}", band(r, "creditBand", "creditScore"));
            println!("  12m revenue  {}", money(n(r, "revenue12mCents"), cur));
            println!("  Open         {} (overdue {}, 60+ days {})", money(n(&v, "openCents"), cur), money(n(&v, "overdueCents"), cur), money(n(&v, "overdue60Cents"), cur));
            if r.get("creditLimitCents").is_some_and(|x| !x.is_null()) {
                println!("  Credit limit {}", money(n(r, "creditLimitCents"), cur));
            }
            for (title, k) in [("Why churn risk", "churnSignals"), ("Why credit risk", "creditSignals")] {
                let sig = arr(&v, k);
                if !sig.is_empty() {
                    println!("\n{title}:");
                    for x in sig { println!("  - {}", s(x, "detail")); }
                }
            }
            let actions = arr(&v, "actions");
            if !actions.is_empty() {
                println!("\nWhat to do:");
                for a in actions { println!("  - {}", a.as_str().unwrap_or("")); }
            }
            let inv: Vec<Vec<String>> = arr(&v, "openInvoices").iter().map(|i| vec![s(i, "invoiceId").into(), s(i, "invoiceDate").into(), s(i, "dueDate").into(), money(n(i, "openCents"), s(i, "currency"))]).collect();
            if !inv.is_empty() {
                println!("\nOpen invoices:");
                table(&[("INVOICE", L), ("DATE", L), ("DUE", L), ("OPEN", R)], inv);
            }
            let orders: Vec<Vec<String>> = arr(&v, "orders").iter().map(order_row).collect();
            if !orders.is_empty() {
                println!("\nOrders:");
                table(&ORDER_COLS, orders);
            }
        }
        Cmd::CheckOrder { customer, amount } => {
            let cents = parse_amount(amount).ok_or(ApiError { status: 2, code: "bad_amount".into(), message: format!("cannot read amount {amount:?}: use 500000, 5,00,000, 5L, 2.5Cr, 250k") })?;
            let v = c.post(&tp("/check-order")?, json!({"customerId": customer, "amountCents": cents}))?;
            if cli.json { return Ok(json_out(&v)); }
            let cur = c.get(&tp(&format!("/customers/{}", enc(customer)))?).map(|x| s(&x["row"], "currency").to_string()).unwrap_or_default();
            print_decision(&v, &cur);
        }
        Cmd::Orders { status, limit } => {
            let v = c.get(&(tp("/orders")? + &query(&[("status", status.clone()), ("limit", Some(limit.to_string()))])))?;
            if cli.json { return Ok(json_out(&v)); }
            table(&ORDER_COLS, items(&v).iter().map(order_row).collect());
        }
        Cmd::Override { order, to, by } => {
            let v = c.post(&tp(&format!("/orders/{}/override", enc(order)))?, json!({"status": to, "person": by}))?;
            if cli.json { return Ok(json_out(&v)); }
            return Ok(print_action(&v));
        }
        Cmd::Score => {
            let v = c.post_empty(&tp("/risk/score")?)?;
            if cli.json { return Ok(json_out(&v)); }
            return Ok(print_action(&v));
        }
        Cmd::DecideOrders => {
            let v = c.post_empty(&tp("/risk/orders")?)?;
            if cli.json { return Ok(json_out(&v)); }
            return Ok(print_action(&v));
        }
        Cmd::Cash(cmd) => {
            let v = c.post_empty(&tp(match cmd { CashCmd::Run => "/cash/run", CashCmd::Resume => "/cash/resume" })?)?;
            if cli.json { return Ok(json_out(&v)); }
            return Ok(print_action(&v));
        }
        Cmd::Receipts { status } => {
            let v = c.get(&tp("/cases")?)?;
            let list: Vec<&Value> = items(&v).iter().filter(|r| status.as_deref().is_none_or(|st| s(r, "status") == st)).collect();
            if cli.json { return Ok(json_out(&Value::Array(list.into_iter().cloned().collect()))); }
            let rows = list.iter().map(|r| vec![s(r, "caseId").into(), s(r, "paymentRef").into(), s(r, "customerId").into(), money(n(r, "amountCents"), s(r, "currency")),
                s(r, "rail").into(), label(s(r, "status")), label(s(r, "exceptionType")), format!("{:.0}%", f(r, "confidence").unwrap_or(0.0) * 100.0)]).collect();
            table(&[("CASE", L), ("PAYMENT REF", L), ("CUSTOMER", L), ("AMOUNT", R), ("RAIL", L), ("STATUS", L), ("EXCEPTION", L), ("CONF", R)], rows);
        }
        Cmd::Receipt { case_id } => {
            let v = c.get(&tp(&format!("/cases/{}", enc(case_id)))?)?;
            if cli.json { return Ok(json_out(&v)); }
            let r = &v["row"];
            let cur = s(r, "currency");
            println!("{} {} {} from {} ({})", s(r, "caseId"), s(r, "paymentRef"), money(n(r, "amountCents"), cur), s(r, "customerId"), label(s(r, "status")));
            println!("{}", s(&v, "explanation"));
            let apps = arr(&v, "applications").iter().map(|a| vec![s(a, "invoiceId").into(), money(n(a, "appliedCents"), cur), money(n(a, "deductionCents"), cur), s(a, "reasonCode").into(), s(a, "matchMethod").into()]).collect();
            table(&[("INVOICE", L), ("APPLIED", R), ("DEDUCTION", R), ("REASON", L), ("MATCH", L)], apps);
            if n(&v, "unappliedCents") != 0 { println!("Unapplied: {}", money(n(&v, "unappliedCents"), cur)); }
            for x in arr(&v, "notes") { println!("note: {}", x.as_str().unwrap_or("")); }
            for a in arr(&v, "approvals") { println!("approved by {} at {}", s(a, "approver"), s(a, "at")); }
        }
        Cmd::Approve { case_id, by } => {
            let v = c.post(&tp(&format!("/cases/{}/approve", enc(case_id)))?, json!({"approver": by}))?;
            if cli.json { return Ok(json_out(&v)); }
            println!("Approved {case_id}. Run `i2c cash resume` to post it.");
        }
        Cmd::Confirm { case_id, by } => {
            let v = c.post(&tp(&format!("/cases/{}/confirm", enc(case_id)))?, json!({"approver": by}))?;
            if cli.json { return Ok(json_out(&v)); }
            return Ok(print_action(&v));
        }
        Cmd::Payments { limit } => {
            let v = c.get(&tp("/intake")?)?;
            if cli.json { return Ok(json_out(&v)); }
            let st = &v["settings"];
            println!("auto mode {}, threshold {:.2}, inbox watch {}", if st["autoPost"].as_bool() == Some(true) { "ON" } else { "OFF" },
                f(st, "minConfidence").unwrap_or(0.0), if st["watchInbox"].as_bool() == Some(true) { "on" } else { "off" });
            let rows = arr(&v, "payments").iter().take(*limit).map(|p| vec![s(p, "detectedAt").into(), s(p, "paymentRef").chars().take(36).collect(),
                p.get("customerId").and_then(Value::as_str).or(p.get("payer").and_then(Value::as_str)).unwrap_or("?").into(),
                money(n(p, "amountCents"), s(p, "currency")), s(p, "rail").into(),
                arr(p, "sources").iter().filter_map(Value::as_str).collect::<Vec<_>>().join(", ") + if p["confirmedByStatement"].as_bool() == Some(true) { " +stmt" } else { "" },
                f(p, "confidence").map(|x| format!("{x:.2}")).unwrap_or("-".into()),
                label(p.get("caseStatus").and_then(Value::as_str).unwrap_or("not processed"))]).collect();
            table(&[("DETECTED", L), ("PAYMENT", L), ("PAYER", L), ("AMOUNT", R), ("RAIL", L), ("SEEN IN", L), ("CONF", R), ("STATUS", L)], rows);
        }
        Cmd::Automode { auto, threshold, watch, by } => {
            let change = auto.is_some() || threshold.is_some() || watch.is_some();
            let v = if change {
                let by = by.clone().unwrap_or_default();
                let onoff = |x: &Option<String>| x.as_ref().map(|v| Value::Bool(v == "on")).unwrap_or(Value::Null);
                c.call("PUT", &tp("/intake/settings")?, Some(json!({"autoPost": onoff(auto), "minConfidence": threshold, "watchInbox": onoff(watch), "by": by})))?
            } else { c.get(&tp("/intake")?)?["settings"].clone() };
            if cli.json { return Ok(json_out(&v)); }
            println!("auto mode {}, confidence threshold {:.2}, inbox watch {}{}", if v["autoPost"].as_bool() == Some(true) { "ON" } else { "OFF" },
                f(&v, "minConfidence").unwrap_or(0.0), if v["watchInbox"].as_bool() == Some(true) { "on" } else { "off" },
                v.get("updatedBy").and_then(Value::as_str).map(|b| format!(" (last changed by {b}, {})", s(&v, "updatedAt"))).unwrap_or_default());
        }
        Cmd::Channels => {
            let v = c.get(&tp("/intake")?)?;
            if cli.json { return Ok(json_out(&arr(&v, "channels").to_vec().into())); }
            let rows = arr(&v, "channels").iter().map(|ch| vec![s(ch, "channelId").into(), s(ch, "kind").into(),
                ch.get("profile").and_then(Value::as_str).unwrap_or("detect").into(), s(ch, "signature").into(),
                ch.get("webhookPath").and_then(Value::as_str).map(|p| format!("POST {p}")).unwrap_or("-".into())]).collect();
            table(&[("CHANNEL", L), ("KIND", L), ("PROFILE", L), ("SIGNATURE", L), ("ENDPOINT", L)], rows);
        }
        Cmd::Audit { subject, action, limit } => {
            let v = c.get(&(tp("/audit")? + &query(&[("subject", subject.clone()), ("action", action.clone()), ("limit", Some(limit.to_string()))])))?;
            if cli.json { return Ok(json_out(&v)); }
            for a in items(&v).iter().rev() {
                let ba = match (a.get("before").and_then(Value::as_str), a.get("after").and_then(Value::as_str)) {
                    (Some(b), Some(x)) => format!("  {b} -> {x}"),
                    _ => String::new(),
                };
                let d = s(a, "details");
                println!("{}  {:<26} {:<26} {}{}{}", s(a, "at"), s(a, "actor"), s(a, "action"), a.get("subject").and_then(Value::as_str).unwrap_or(""),
                    ba, if d == "{}" { String::new() } else { format!("  {}", d.chars().take(200).collect::<String>()) });
            }
        }
        Cmd::Invoices { status, search, limit } => {
            let v = c.get(&(tp("/invoices")? + &query(&[("status", status.clone()), ("q", search.clone()), ("limit", Some(limit.to_string()))])))?;
            if cli.json { return Ok(json_out(&v)); }
            let rows = items(&v).iter().map(|i| vec![s(i, "invoiceId").into(), s(i, "customerName").into(), s(i, "invoiceDate").into(), s(i, "dueDate").into(),
                money(n(i, "amountCents"), s(i, "currency")), money(n(i, "openCents"), s(i, "currency"))]).collect();
            table(&[("INVOICE", L), ("CUSTOMER", L), ("DATE", L), ("DUE", L), ("AMOUNT", R), ("OPEN", R)], rows);
        }
        Cmd::Bank(BankCmd::List) => {
            let v = c.get(&tp("/bank-files")?)?;
            if cli.json { return Ok(json_out(&v)); }
            table(&[("FILE", L), ("FORMAT", L), ("BYTES", R), ("MODIFIED", L)], items(&v).iter().map(|b| vec![s(b, "name").into(), s(b, "format").into(), n(b, "bytes").to_string(), s(b, "modified").into()]).collect());
        }
        Cmd::Bank(BankCmd::Upload { file }) => {
            let content = std::fs::read_to_string(file).map_err(|e| ApiError { status: 2, code: "file".into(), message: format!("{file}: {e}") })?;
            let name = std::path::Path::new(file).file_name().and_then(|x| x.to_str()).unwrap_or("upload.txt");
            let v = c.post(&tp("/bank-files")?, json!({"name": name, "content": content}))?;
            if cli.json { return Ok(json_out(&v)); }
            println!("Uploaded {}, read as {} ({} bytes). New payments in it are matched now: `i2c payments`.", s(&v, "name"), s(&v, "format"), n(&v, "bytes"));
        }
        Cmd::Payables(PayCmd::Bills) => {
            let v = c.get(&tp("/bills")?)?;
            if cli.json { return Ok(json_out(&v)); }
            let rows = items(&v).iter().map(|b| vec![s(b, "billId").into(), s(b, "vendorName").into(), s(b, "vendorBillNo").into(), s(b, "dueDate").into(),
                money(n(b, "openCents"), s(b, "currency")), label(s(b, "status")), if b["bankVerified"].as_bool() == Some(true) { "yes".into() } else { "NO".into() }]).collect();
            table(&[("BILL", L), ("VENDOR", L), ("VENDOR BILL", L), ("DUE", L), ("OPEN", R), ("STATUS", L), ("BANK OK", L)], rows);
        }
        Cmd::Payables(PayCmd::Runs) => {
            let v = c.get(&tp("/runs")?)?;
            if cli.json { return Ok(json_out(&v)); }
            for r in items(&v) {
                println!("{} {} {} · {} payment(s){}{}", s(r, "runId"), label(s(r, "status")), money(n(r, "totalCents"), s(r, "currency")), arr(r, "payments").len(),
                    r.get("approvedBy").and_then(Value::as_str).map(|a| format!(" · approved by {a}")).unwrap_or_default(),
                    r.get("fileName").and_then(Value::as_str).map(|a| format!(" · file {a}")).unwrap_or_default());
            }
        }
        Cmd::Payables(PayCmd::Propose { as_of, execution_date }) => {
            let v = c.post(&tp("/runs/propose")?, json!({"asOf": as_of, "executionDate": execution_date}))?;
            if cli.json { return Ok(json_out(&v)); }
            return Ok(print_action(&v));
        }
        Cmd::Payables(PayCmd::Approve { run_id, by }) => {
            let v = c.post(&tp(&format!("/runs/{}/approve", enc(run_id)))?, json!({"approver": by}))?;
            if cli.json { return Ok(json_out(&v)); }
            println!("Approved {run_id}. Run `i2c payables release --execution-date ...` to build the bank file.");
        }
        Cmd::Payables(PayCmd::Release { execution_date }) => {
            let v = c.post(&tp("/runs/release")?, json!({"executionDate": execution_date}))?;
            if cli.json { return Ok(json_out(&v)); }
            return Ok(print_action(&v));
        }
        Cmd::Onboard(OnboardCmd::Status) => {
            let v = c.get(&tp("/onboarding")?)?;
            if cli.json { return Ok(json_out(&v)); }
            println!("{}: {} bank account(s), {} customers, {} invoices, {} vendors, {} bills, {} scored", s(&v["tenant"], "name"),
                n(&v, "bankAccounts"), n(&v, "customers"), n(&v, "invoices"), n(&v, "vendors"), n(&v, "bills"), n(&v, "scored"));
            for st in arr(&v, "steps") { println!("  {:<12} {}", label(s(st, "status")), n(st, "n")); }
        }
        Cmd::Onboard(OnboardCmd::CreateTenant { id, name, country, currency, gstin, pan, address, city, pin, state_code, upi_vpa, terms }) => {
            let v = c.post("/tenants", json!({"id": id, "name": name, "country": country.to_uppercase(), "baseCurrency": currency.to_uppercase(),
                "gstin": gstin, "pan": pan, "addressLine1": address, "city": city, "pin": pin, "stateCode": state_code, "upiVpa": upi_vpa, "invoiceTerms": terms}))?;
            if cli.json { return Ok(json_out(&v)); }
            println!("Created tenant {id}. Next: `i2c -t {id} onboard add-bank ...`, then `i2c -t {id} onboard import customers customers.csv`.");
        }
        Cmd::Onboard(OnboardCmd::AddBank { account_id, bank, account_no, bank_id, currency, channel, default_for_payments }) => {
            let v = c.post(&tp("/bank-accounts")?, json!({"accountId": account_id, "bankName": bank, "accountNo": account_no.replace(' ', ""), "bankId": bank_id.to_uppercase(),
                "currency": currency.to_uppercase(), "channel": channel, "defaultForPayments": default_for_payments}))?;
            if cli.json { return Ok(json_out(&v)); }
            println!("Added bank account {account_id} ({bank}).");
        }
        Cmd::Onboard(OnboardCmd::Import { kind, file }) => {
            let csv = std::fs::read_to_string(file).map_err(|e| ApiError { status: 2, code: "file".into(), message: format!("{file}: {e}") })?;
            let v = c.post(&tp("/import")?, json!({"kind": kind, "csv": csv}))?;
            if cli.json { return Ok(json_out(&v)); }
            let errs = arr(&v, "errors");
            if errs.is_empty() {
                println!("{} ({} {} imported)", s(&v, "message"), n(&v, "accepted"), kind);
            } else {
                eprintln!("{}", s(&v, "message"));
                table(&[("LINE", R), ("FIELD", L), ("PROBLEM", L)], errs.iter().map(|e| vec![n(e, "line").to_string(), s(e, "field").into(), s(e, "message").into()]).collect());
                return Ok(Out::Exit(1));
            }
        }
        Cmd::Admin(cmd) => return admin(cli, c, cmd),
        Cmd::Requests => {
            let v = c.get(&tp("/requests")?)?;
            if cli.json { return Ok(json_out(&v)); }
            let rows = arr(&v, "requests").iter().map(|r| vec![s(r, "requestId").into(), s(r, "invoiceId").into(), s(r, "customerName").chars().take(26).collect(),
                money(n(r, "amountCents"), s(r, "currency")), money(n(r, "paidCents"), s(r, "currency")), label(s(r, "status")), label(s(r, "settlementStatus")),
                arr(r, "modes").iter().filter_map(Value::as_str).collect::<Vec<_>>().join(" ")]).collect();
            table(&[("REQUEST", L), ("INVOICE", L), ("CUSTOMER", L), ("AMOUNT", R), ("PAID", R), ("STATUS", L), ("SETTLEMENT", L), ("MODES", L)], rows);
            let st: Vec<String> = arr(&v, "settlements").iter().take(10).map(|x| format!("  {} {} {} net {} fees {} utr {} -> {}", s(x, "at"), s(x, "processor"), s(x, "settlementId"),
                money(n(x, "netCents"), s(x, "currency")), money(n(x, "feeCents") + n(x, "taxCents"), s(x, "currency")), x.get("utr").and_then(Value::as_str).unwrap_or("-"), label(s(x, "status")))).collect();
            if !st.is_empty() { println!("\nprocessor payouts:\n{}", st.join("\n")); }
            let ps: Vec<String> = arr(&v, "processors").iter().map(|p| format!("{}{}", s(p, "id"), if p["connected"].as_bool() == Some(true) { "*" } else { "" })).collect();
            println!("\nprocessors (* connected): {}", ps.join(" "));
        }
        Cmd::Request(RequestCmd::Create { invoice, by, modes, days, purpose, license }) => {
            let v = c.post(&tp("/requests")?, json!({"invoiceId": invoice, "by": by, "modes": modes, "expiresInDays": days, "purpose": purpose, "licenseRef": license}))?;
            if cli.json { return Ok(json_out(&v)); }
            println!("{} {} ({}): {}", s(&v, "requestId"), label(s(&v, "status")), label(s(&v, "verdict")), s(&v, "summary"));
            println!("modes: {}", arr(&v, "modes").iter().filter_map(Value::as_str).collect::<Vec<_>>().join(", "));
            println!("customer's pay page: {}{}", cli.url.trim_end_matches('/'), s(&v, "payPath"));
        }
        Cmd::Request(RequestCmd::Show { request_id }) => {
            let v = c.get(&tp(&format!("/requests/{}", enc(request_id)))?)?;
            if cli.json { return Ok(json_out(&v)); }
            let r = &v["row"];
            println!("{} for {} ({}): {} of {} paid · status {} · settlement {} · expires {}", s(r, "requestId"), s(r, "invoiceId"), s(r, "customerName"),
                money(n(r, "paidCents"), s(r, "currency")), money(n(r, "amountCents"), s(r, "currency")), label(s(r, "status")), label(s(r, "settlementStatus")), s(r, "expiresAt"));
            println!("route: {}  reference to quote: {}", s(&v, "summary"), s(&v, "reference"));
            for m in arr(&v, "modes") {
                println!("\n  [{}] {} ({})  settles {}", label(s(m, "status")), s(m, "title"), arr(m, "rails").iter().filter_map(Value::as_str).collect::<Vec<_>>().join("/"), s(m, "settlement"));
                for i in arr(m, "instructions") { println!("      {:<34} {}", s(i, "label"), s(i, "value")); }
                if let Some(l) = m.get("link").and_then(Value::as_str) { println!("      {:<34} {}", "link", l); }
            }
            for w in arr(&v, "withheld") { println!("  not offered: {}: {}", s(w, "label"), s(w, "value")); }
            let pays = arr(&v, "payments");
            if !pays.is_empty() {
                println!();
                table(&[("AT", L), ("PROCESSOR", L), ("PAYMENT", L), ("AMOUNT", R), ("FEES", R), ("STATUS", L), ("POSTING", L), ("PAYOUT", L)],
                    pays.iter().map(|p| vec![s(p, "at").into(), s(p, "processor").into(), s(p, "paymentId").into(), money(n(p, "amountCents"), s(p, "currency")),
                        money(n(p, "feeCents") + n(p, "taxCents"), s(p, "currency")), s(p, "status").into(), label(s(p, "postingStatus")),
                        p.get("settlementId").and_then(Value::as_str).unwrap_or(if s(p, "status") == "captured" { "pending" } else { "-" }).into()]).collect());
            }
            println!("\ntimeline:");
            for a in arr(&v, "timeline") { println!("  {}  {:<28} {:<28} {}", s(a, "at"), s(a, "actor"), s(a, "action"), s(a, "details").chars().take(140).collect::<String>()); }
        }
        Cmd::Request(RequestCmd::Clear { request_id, by, note }) => {
            let v = c.post(&tp(&format!("/requests/{}/clear", enc(request_id)))?, json!({"by": by, "note": note}))?;
            if cli.json { return Ok(json_out(&v)); }
            println!("{} cleared: now {}", request_id, label(s(&v["row"], "status")));
        }
        Cmd::Request(RequestCmd::Cancel { request_id, by, note }) => {
            let v = c.post(&tp(&format!("/requests/{}/cancel", enc(request_id)))?, json!({"by": by, "note": note}))?;
            if cli.json { return Ok(json_out(&v)); }
            println!("{} cancelled", request_id);
        }
        Cmd::Request(RequestCmd::Simulate { request_id, processor, kind }) => {
            let v = c.post(&tp(&format!("/requests/{}/simulate", enc(request_id)))?, json!({"processor": processor, "kind": kind}))?;
            if cli.json { return Ok(json_out(&v)); }
            return Ok(print_action(&v));
        }
        Cmd::Route { from, to, currency, amount, direction, name, bank_id, region, purpose, license } => {
            let cents = parse_amount(amount).ok_or(ApiError { status: 2, code: "amount".into(), message: format!("can't read amount {amount}") })?;
            let v = c.post(&tp("/routes")?, json!({"fromCountry": from, "toCountry": to, "currency": currency, "amountCents": cents, "direction": direction,
                "counterpartyName": name, "counterpartyBankId": bank_id, "counterpartyRegion": region, "purpose": purpose, "licenseRef": license}))?;
            if cli.json { return Ok(json_out(&v)); }
            println!("{} -> {} {} : {}", s(&v, "fromCountry"), s(&v, "toCountry"), money(n(&v, "amountCents"), s(&v, "currency")), s(&v, "summary").to_uppercase());
            println!();
            for g in arr(&v, "regimes") { println!("  {:<12} {:<12} {}  [{}]", s(g, "regime"), label(s(g, "status")), s(g, "finding").chars().take(220).collect::<String>(), s(g, "appliesBecause")); }
            for h in arr(&v, "screening") { println!("  SCREENING   {} matches {} (listed by {}){}", s(h, "value"), s(h, "listedAs"),
                arr(h, "regimes").iter().filter_map(Value::as_str).collect::<Vec<_>>().join(", "), if h["applies"].as_bool() == Some(true) { "  <- binding here" } else { "" }); }
            println!();
            table(&[("RAIL", L), ("STATUS", L), ("SETTLES", L), ("WHY / NOTES", L)], arr(&v, "routes").iter().map(|r| vec![s(r, "rail").into(), label(s(r, "status")),
                s(r, "settlement").into(), { let mut w = arr(r, "reasons").iter().filter_map(Value::as_str).collect::<Vec<_>>().join("; ");
                    let p = arr(r, "processors").iter().filter_map(Value::as_str).collect::<Vec<_>>().join(", ");
                    if !p.is_empty() { w = format!("via {p}. {w}"); } w.chars().take(150).collect() }]).collect());
            for q in arr(&v, "requirements") { println!("  - {}", q.as_str().unwrap_or("")); }
            for q in arr(&v, "notes") { println!("  note: {}", q.as_str().unwrap_or("")); }
            println!("\nrules as of {}. {}", s(&v, "rulesAsOf"), s(&v, "disclaimer"));
            if s(&v, "verdict") == "prohibited" { return Ok(Out::Exit(1)); }
        }
        Cmd::RouteClear { vendor, by, note, days } => {
            let v = c.post(&tp("/routes/clear")?, json!({"subject": format!("vendor:{vendor}"), "by": by, "note": note, "days": days}))?;
            if cli.json { return Ok(json_out(&v)); }
            return Ok(print_action(&v));
        }
        Cmd::Settle { invoice, amount, method, reference, by } => {
            let cents = parse_amount(amount).ok_or(ApiError { status: 2, code: "amount".into(), message: format!("can't read amount {amount}") })?;
            let v = c.post(&tp("/settle")?, json!({"invoiceId": invoice, "amountCents": cents, "method": method, "reference": reference, "by": by}))?;
            if cli.json { return Ok(json_out(&v)); }
            return Ok(print_action(&v));
        }
        Cmd::Api { method, path, data } => {
            let body = match data {
                Some(d) => Some(serde_json::from_str(d).map_err(|e| ApiError { status: 2, code: "bad_json".into(), message: format!("--data: {e}") })?),
                None => None,
            };
            let p = path.strip_prefix("/api").unwrap_or(path);
            let v = c.call(&method.to_uppercase(), &if p.starts_with('/') { p.to_string() } else { format!("/{p}") }, body)?;
            return Ok(json_out(&v));
        }
    }
    Ok(Out::Done)
}

const ORDER_COLS: [(&str, fmt::Align); 7] = [("ORDER", L), ("CUSTOMER", L), ("DATE", L), ("AMOUNT", R), ("STATUS", L), ("WHY", L), ("DECIDED BY", L)];

fn order_row(o: &Value) -> Vec<String> {
    let why = o.get("decision").filter(|d| !d.is_null()).map(|d| arr(d, "reasons").first().and_then(Value::as_str).unwrap_or("").to_string()).unwrap_or_default();
    vec![s(o, "orderId").into(), s(o, "customerName").into(), s(o, "orderDate").into(), money(n(o, "amountCents"), s(o, "currency")), label(s(o, "status")), why,
         s(o, "decidedBy").into()]
}

fn print_decision(d: &Value, cur: &str) {
    println!("Decision: {} (credit risk {} {:.2})", label(s(d, "decision")).to_uppercase(), s(d, "creditBand"), f(d, "creditScore").unwrap_or(0.0));
    println!("  Order {} · exposure after {}{}", money(n(d, "orderCents"), cur), money(n(d, "exposureAfterCents"), cur),
        if d.get("creditLimitCents").is_some_and(|x| !x.is_null()) { format!(" · limit {}", money(n(d, "creditLimitCents"), cur)) } else { String::new() });
    for r in arr(d, "reasons") { println!("  - {}", r.as_str().unwrap_or("")); }
    let conds = arr(d, "conditions");
    if !conds.is_empty() {
        println!("Conditions:");
        for r in conds { println!("  - {}", r.as_str().unwrap_or("")); }
    }
}

fn admin(cli: &Cli, c: &Client, cmd: &AdminCmd) -> Result<Out, ApiError> {
    let json_out = |v: &Value| {
        println!("{}", serde_json::to_string_pretty(v).unwrap_or_default());
    };
    match cmd {
        AdminCmd::Tenants => {
            let v = c.get("/admin/tenants")?;
            if cli.json { json_out(&v); return Ok(Out::Done); }
            let rows = items(&v).iter().map(|t| vec![s(&t["tenant"], "id").into(), s(&t["tenant"], "name").into(), n(t, "customers").to_string(), n(t, "invoices").to_string(),
                amounts(t, "openReceivables"), count(t, "receipts", "awaiting_approval").to_string(), count(t, "receipts", "needs_review").to_string(),
                format!("{} / {}", n(t, "critical"), n(t, "high")), n(t, "ordersWaiting").to_string(), s(t, "scoredAt").into(), s(t, "lastActivity").into()]).collect();
            table(&[("TENANT", L), ("NAME", L), ("CUSTOMERS", R), ("INVOICES", R), ("OPEN AR", R), ("TO APPROVE", R), ("TO REVIEW", R), ("CRIT/HIGH", R), ("ORDERS", R), ("SCORED", L), ("LAST RUN (UTC)", L)], rows);
        }
        AdminCmd::Health => {
            let v = c.get("/admin/health")?;
            let down = arr(&v, "services").iter().filter(|x| x["up"].as_bool() != Some(true)).count();
            if cli.json { json_out(&v); } else {
                let rows = arr(&v, "services").iter().map(|x| vec![s(x, "name").into(), if x["up"].as_bool() == Some(true) { "up".into() } else { "DOWN".into() },
                    format!("{} ms", n(x, "latencyMs")), s(x, "detail").into(), s(x, "url").into()]).collect();
                table(&[("SERVICE", L), ("STATE", L), ("TIME", R), ("DETAIL", L), ("ADDRESS", L)], rows);
                println!("{}", if down == 0 { "All services up.".to_string() } else { format!("{down} service(s) down.") });
            }
            return Ok(if down == 0 { Out::Done } else { Out::Exit(3) });
        }
        AdminCmd::Policy => {
            let v = c.get("/admin/policy")?;
            if cli.json { json_out(&v); return Ok(Out::Done); }
            println!("Approval needed at or above:");
            for t in arr(&v, "thresholds") {
                let cur = s(t, "currency");
                println!("  {:<8} {}", cur, if cur == "default" { (n(t, "cents") / 100).to_string() } else { money(n(t, "cents"), cur) });
            }
            println!();
            for a in arr(&v, "agents") {
                println!("{}", s(a, "agent"));
                let has = |k: &str, t: &str| arr(a, k).iter().any(|x| x.as_str() == Some(t));
                for tool in arr(a, "allow") {
                    let t = tool.as_str().unwrap_or("");
                    let note = if has("alwaysApprove", t) { "  (approver always)" } else if has("aboveThreshold", t) { "  (approver at or above threshold)" } else { "" };
                    println!("  {t}{note}");
                }
            }
            println!("\nSource: {}", s(&v, "source"));
        }
        AdminCmd::Trace { agent, tool, run, decision, problems, limit, args } => {
            let q = query(&[("tenant", cli.tenant.clone()), ("agent", agent.clone()), ("tool", tool.clone()), ("run", run.clone()), ("decision", decision.clone()),
                ("problems", problems.then(|| "1".to_string())), ("limit", Some(limit.to_string()))]);
            let v = c.get(&format!("/admin/trace{q}"))?;
            if cli.json { json_out(&v); return Ok(Out::Done); }
            for r in items(&v) {
                let outcome = if s(r, "decision") != "allowed" {
                    if s(r, "reason") == "approval_required" { "HELD".to_string() } else { format!("BLOCKED {}", s(r, "reason")) }
                } else if n(r, "httpStatus") >= 400 { format!("ERROR {}", n(r, "httpStatus")) } else { "ok".into() };
                println!("{}  {:<10} {:<17} {:<36} {:<10} {}  {}ms", s(r, "at"), s(r, "tenantId"), s(r, "agent"), format!("{}/{}", s(r, "server"), s(r, "tool")), outcome, s(r, "runId"), n(r, "latencyMs"));
                if *args && !s(r, "arguments").is_empty() { println!("    {}", s(r, "arguments")); }
            }
        }
        AdminCmd::Activity { hours } => {
            let v = c.get(&format!("/admin/activity?hours={hours}"))?;
            if cli.json { json_out(&v); return Ok(Out::Done); }
            let rows = items(&v).iter().map(|a| vec![s(a, "agent").into(), s(a, "tenantId").into(), n(a, "calls").to_string(), n(a, "blocked").to_string(), n(a, "approvalHolds").to_string(),
                n(a, "errors").to_string(), format!("{:.0}", f(a, "avgMs").unwrap_or(0.0)), format!("{:.0}", f(a, "p95Ms").unwrap_or(0.0)), s(a, "lastAt").into()]).collect();
            table(&[("AGENT", L), ("TENANT", L), ("CALLS", R), ("BLOCKED", R), ("HELD", R), ("ERRORS", R), ("AVG MS", R), ("P95 MS", R), ("LAST (UTC)", L)], rows);
        }
        AdminCmd::Approvals => {
            let v = c.get("/admin/approvals")?;
            if cli.json { json_out(&v); return Ok(Out::Done); }
            table(&[("WHEN (UTC)", L), ("WHAT", L), ("APPROVER", L), ("AMOUNT", R)],
                items(&v).iter().map(|a| vec![s(a, "at").into(), s(a, "subject").into(), s(a, "approver").into(), money(n(a, "amountCents"), s(a, "currency"))]).collect());
        }
        AdminCmd::Synth { tenant, customers, months, receipts, seed } => {
            if !tenant.starts_with("synth-") {
                return Err(ApiError { status: 2, code: "invalid".into(), message: "tenant must start with synth- (it is replaced wholesale)".into() });
            }
            let v = c.post("/admin/synth", json!({"tenant": tenant, "customers": customers, "months": months, "receipts": receipts, "seed": seed}))?;
            if cli.json { json_out(&v); return Ok(Out::Done); }
            return Ok(print_action(&v));
        }
    }
    Ok(Out::Done)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn amounts_people_type() {
        assert_eq!(parse_amount("500000"), Some(50_000_000));
        assert_eq!(parse_amount("5,00,000"), Some(50_000_000));
        assert_eq!(parse_amount("5L"), Some(50_000_000));
        assert_eq!(parse_amount("2.5Cr"), Some(2_500_000_000));
        assert_eq!(parse_amount("₹ 1,250.50"), Some(125_050));
        assert_eq!(parse_amount("250k"), Some(25_000_000));
        assert_eq!(parse_amount("1.2M"), Some(120_000_000));
        assert_eq!(parse_amount("abc"), None);
        assert_eq!(parse_amount("-5"), None);
    }

    #[test]
    fn query_strings_skip_empty_and_encode() {
        assert_eq!(query(&[("a", None), ("q", Some("Patna & Co".into())), ("b", Some(String::new()))]), "?q=Patna%20%26%20Co");
        assert_eq!(query(&[("a", None)]), "");
    }

    #[test]
    fn longs_as_strings() {
        let v = json!({"a": "12345678901234567", "b": 5, "c": 2.0});
        assert_eq!(n(&v, "a"), 12_345_678_901_234_567);
        assert_eq!(n(&v, "b"), 5);
        assert_eq!(n(&v, "c"), 2);
    }

    #[test]
    fn base_url_gets_api_suffix_once() {
        assert_eq!(Client::new("http://localhost:3000/", None).base, "http://localhost:3000/api");
        assert_eq!(Client::new("http://api:8090/api", None).base, "http://api:8090/api");
    }
}
