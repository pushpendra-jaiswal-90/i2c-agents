//! Cash forecast and pay-date prediction. Statistics, no machine learning, deterministic.
//!
//! Each open invoice gets 20 equally likely pay dates: the 20 quantiles of how its customer's past invoices landed
//! against their due date (last 60 paid), shrunk toward the overall pattern when the history is thin, shifted by the
//! product line's own lateness and by what past disputes added. Promises move a share of the draws to the promised
//! date (the customer's keep rate); the customer's usual short-payment rate and a default allowance from the
//! credit-risk score (larger the more overdue) take amounts off. Invoices not raised yet come from each product
//! line's billing run-rate.
use chrono::NaiveDate;
use schemars::JsonSchema;
use serde::{Deserialize, Serialize};
use std::collections::HashMap;

pub const DRAWS: usize = 20;
const SHRINK_K: f64 = 10.0;
const HISTORY: usize = 60;

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema)]
pub struct PaidInvoice {
    pub customer_id: String,
    #[serde(default)]
    pub product_line: Option<String>,
    /// ISO date
    pub due_date: String,
    pub paid_date: String,
    #[serde(default)]
    pub disputed: bool,
    /// Share of the invoice the customer short-paid (deductions), 0..1
    #[serde(default)]
    pub short_share: f64,
}

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema)]
pub struct OpenInvoice {
    pub invoice_id: String,
    pub customer_id: String,
    #[serde(default)]
    pub product_line: Option<String>,
    pub due_date: String,
    pub open_cents: i64,
    #[serde(default)]
    pub disputed: bool,
    /// Promised pay date, if the customer promised
    #[serde(default)]
    pub promise_date: Option<String>,
    /// Default probability from the credit-risk score, 0..1
    #[serde(default)]
    pub default_probability: f64,
}

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema)]
pub struct RunRate {
    pub product_line: String,
    /// Billing per week, in minor units
    pub weekly_cents: i64,
    /// Days from invoice to due date
    pub terms_days: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema)]
pub struct CustomerPromiseStats {
    pub customer_id: String,
    /// Share of promises this customer kept, 0..1
    pub keep_rate: f64,
}

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema)]
pub struct ForecastRequest {
    pub as_of: String,
    #[serde(default = "default_weeks")]
    pub weeks: usize,
    pub history: Vec<PaidInvoice>,
    pub open: Vec<OpenInvoice>,
    #[serde(default)]
    pub run_rates: Vec<RunRate>,
    #[serde(default)]
    pub promise_stats: Vec<CustomerPromiseStats>,
}
fn default_weeks() -> usize {
    13
}

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema, PartialEq)]
pub struct Week {
    pub week: usize,
    pub starts: String,
    /// Mean over the 20 scenarios
    pub expected_cents: i64,
    pub low_cents: i64,
    pub high_cents: i64,
    pub from_open_cents: i64,
    pub from_run_rate_cents: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema)]
pub struct PayDate {
    pub invoice_id: String,
    pub customer_id: String,
    /// Median of the 20 draws
    pub expected_date: String,
    pub earliest_date: String,
    pub latest_date: String,
    pub expected_days_late: i64,
    /// Expected cash after short-payment and default allowances
    pub expected_cents: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema)]
pub struct ForecastResult {
    pub as_of: String,
    pub weeks: Vec<Week>,
    pub total_expected_cents: i64,
    pub total_low_cents: i64,
    pub total_high_cents: i64,
    pub from_open_cents: i64,
    pub beyond_horizon_cents: i64,
    pub overall_days_late: f64,
    pub pay_dates: Vec<PayDate>,
}

fn d(s: &str) -> Result<NaiveDate, String> {
    NaiveDate::parse_from_str(&s[..s.len().min(10)], "%Y-%m-%d").map_err(|e| format!("invalid_date: {s}: {e}"))
}

fn mean(v: &[f64]) -> f64 {
    if v.is_empty() { 0.0 } else { v.iter().sum::<f64>() / v.len() as f64 }
}

/// The 20 quantiles (at (i + 0.5) / 20) of a sample.
pub fn quantiles(sample: &[f64]) -> [f64; DRAWS] {
    let mut s = sample.to_vec();
    s.sort_by(|a, b| a.partial_cmp(b).unwrap());
    let mut out = [0.0; DRAWS];
    if s.is_empty() {
        return out;
    }
    for (i, o) in out.iter_mut().enumerate() {
        let p = (i as f64 + 0.5) / DRAWS as f64;
        let pos = p * (s.len() - 1) as f64;
        let lo = pos.floor() as usize;
        let hi = pos.ceil() as usize;
        *o = s[lo] + (s[hi] - s[lo]) * (pos - lo as f64);
    }
    out
}

struct Model {
    overall: Vec<f64>,
    overall_mean: f64,
    by_customer: HashMap<String, Vec<f64>>,
    product_offset: HashMap<String, f64>,
    dispute_extra: f64,
    short_rate: HashMap<String, f64>,
}

fn model(history: &[PaidInvoice]) -> Result<Model, String> {
    let mut rows: Vec<(&PaidInvoice, f64, NaiveDate)> = Vec::new();
    for h in history {
        let due = d(&h.due_date)?;
        let paid = d(&h.paid_date)?;
        rows.push((h, (paid - due).num_days() as f64, paid));
    }
    rows.sort_by(|a, b| b.2.cmp(&a.2)); // newest first
    let overall: Vec<f64> = rows.iter().map(|r| r.1).collect();
    let overall_mean = mean(&overall);
    let mut by_customer: HashMap<String, Vec<f64>> = HashMap::new();
    let mut short: HashMap<String, Vec<f64>> = HashMap::new();
    for (h, late, _) in &rows {
        let v = by_customer.entry(h.customer_id.clone()).or_default();
        if v.len() < HISTORY {
            v.push(*late);
            short.entry(h.customer_id.clone()).or_default().push(h.short_share.clamp(0.0, 1.0));
        }
    }
    let mut by_line: HashMap<String, Vec<f64>> = HashMap::new();
    for (h, late, _) in &rows {
        if let Some(p) = &h.product_line {
            by_line.entry(p.clone()).or_default().push(*late);
        }
    }
    let product_offset = by_line.into_iter().map(|(k, v)| {
        let n = v.len() as f64;
        (k, (mean(&v) - overall_mean) * n / (n + SHRINK_K))
    }).collect();
    let disputed: Vec<f64> = rows.iter().filter(|r| r.0.disputed).map(|r| r.1).collect();
    let dispute_extra = if disputed.len() >= 3 { (mean(&disputed) - overall_mean).max(0.0) } else { 15.0 };
    let short_rate = short.into_iter().map(|(k, v)| (k, mean(&v))).collect();
    Ok(Model { overall, overall_mean, by_customer, product_offset, dispute_extra, short_rate })
}

impl Model {
    /// 20 days-late draws for one invoice
    fn draws(&self, customer: &str, product: Option<&str>, disputed: bool) -> [f64; DRAWS] {
        let own = self.by_customer.get(customer).map(|v| v.as_slice()).unwrap_or(&[]);
        let n = own.len() as f64;
        // shape from the customer's own landings when there are enough, else the overall shape;
        // location shrunk toward the overall mean
        let base = if own.len() >= 5 { quantiles(own) } else { quantiles(&self.overall) };
        let raw_mean = if own.len() >= 5 { mean(own) } else { self.overall_mean };
        let shrunk = (n * mean(own) + SHRINK_K * self.overall_mean) / (n + SHRINK_K);
        let shift = shrunk - raw_mean
            + product.and_then(|p| self.product_offset.get(p)).copied().unwrap_or(0.0)
            + if disputed { self.dispute_extra } else { 0.0 };
        let mut out = base;
        for x in out.iter_mut() {
            *x += shift;
        }
        out
    }
}

pub fn forecast(req: &ForecastRequest) -> Result<ForecastResult, String> {
    let as_of = d(&req.as_of)?;
    let weeks = req.weeks.clamp(1, 52);
    let horizon_end = as_of + chrono::Duration::days(7 * weeks as i64);
    let m = model(&req.history)?;
    let keep: HashMap<&str, f64> = req.promise_stats.iter().map(|p| (p.customer_id.as_str(), p.keep_rate.clamp(0.0, 1.0))).collect();
    // scenarios[s][w]
    let mut open_s = vec![vec![0f64; weeks]; DRAWS];
    let mut run_s = vec![vec![0f64; weeks]; DRAWS];
    let mut beyond = 0f64;
    let mut pay_dates = Vec::new();
    let week_of = |date: NaiveDate| -> Option<usize> {
        let days = (date - as_of).num_days();
        if days < 0 { Some(0) } else if date >= horizon_end { None } else { Some((days / 7) as usize) }
    };
    for inv in &req.open {
        let due = d(&inv.due_date)?;
        let draws = m.draws(&inv.customer_id, inv.product_line.as_deref(), inv.disputed);
        let overdue = (as_of - due).num_days().max(0) as f64;
        let allowance = (inv.default_probability * (1.0 + (overdue / 90.0).min(2.0))).clamp(0.0, 1.0);
        let short = m.short_rate.get(&inv.customer_id).copied().unwrap_or(0.0);
        let cash = inv.open_cents as f64 * (1.0 - short) * (1.0 - allowance);
        let promise = match &inv.promise_date { Some(p) => Some(d(p)?), None => None };
        let kept = promise.map(|_| (keep.get(inv.customer_id.as_str()).copied().unwrap_or(0.6) * DRAWS as f64).round() as usize).unwrap_or(0);
        let mut dates = Vec::with_capacity(DRAWS);
        for (s, late) in draws.iter().enumerate() {
            let mut date = due + chrono::Duration::days(late.round() as i64);
            // promises: the first `kept` draws land on the promised date
            if let Some(p) = promise { if s < kept { date = p; } }
            // money not yet in by today lands from today on
            if date < as_of { date = as_of + chrono::Duration::days(((s as i64) % 7) + 1); }
            dates.push(date);
            match week_of(date) {
                Some(w) => open_s[s][w] += cash,
                None => beyond += cash / DRAWS as f64,
            }
        }
        let mut sorted = dates.clone();
        sorted.sort();
        let median = sorted[DRAWS / 2];
        pay_dates.push(PayDate {
            invoice_id: inv.invoice_id.clone(),
            customer_id: inv.customer_id.clone(),
            expected_date: median.to_string(),
            earliest_date: sorted[1].to_string(),
            latest_date: sorted[DRAWS - 2].to_string(),
            expected_days_late: (median - due).num_days(),
            expected_cents: cash.round() as i64,
        });
    }
    // invoices not raised yet: billed every week at the run rate, due after the terms, landing like the overall pattern
    let overall_q = quantiles(&m.overall);
    for rr in &req.run_rates {
        let off = m.product_offset.get(&rr.product_line).copied().unwrap_or(0.0);
        for wk in 0..weeks {
            let billed = as_of + chrono::Duration::days(7 * wk as i64 + 3);
            let due = billed + chrono::Duration::days(rr.terms_days);
            for (s, late) in overall_q.iter().enumerate() {
                let date = due + chrono::Duration::days((late + off).round() as i64);
                if let Some(w) = week_of(date) { run_s[s][w] += rr.weekly_cents as f64; }
            }
        }
    }
    // scenario s: every invoice pays on its s-th draw; the expectation is the mean over scenarios
    let mut out_weeks = Vec::new();
    let (mut tot, mut from_open) = (0f64, 0f64);
    let mut scen_totals = vec![0f64; DRAWS];
    for w in 0..weeks {
        let per: Vec<f64> = (0..DRAWS).map(|s| open_s[s][w] + run_s[s][w]).collect();
        let exp_open: f64 = (0..DRAWS).map(|s| open_s[s][w]).sum::<f64>() / DRAWS as f64;
        let exp_run: f64 = (0..DRAWS).map(|s| run_s[s][w]).sum::<f64>() / DRAWS as f64;
        let mut sorted = per.clone();
        sorted.sort_by(|a, b| a.partial_cmp(b).unwrap());
        for s in 0..DRAWS { scen_totals[s] += per[s]; }
        let exp = exp_open + exp_run;
        tot += exp;
        from_open += exp_open;
        out_weeks.push(Week {
            week: w + 1,
            starts: (as_of + chrono::Duration::days(7 * w as i64)).to_string(),
            expected_cents: exp.round() as i64,
            low_cents: sorted[2].round() as i64,
            high_cents: sorted[DRAWS - 3].round() as i64,
            from_open_cents: exp_open.round() as i64,
            from_run_rate_cents: exp_run.round() as i64,
        });
    }
    scen_totals.sort_by(|a, b| a.partial_cmp(b).unwrap());
    Ok(ForecastResult {
        as_of: as_of.to_string(),
        weeks: out_weeks,
        total_expected_cents: tot.round() as i64,
        total_low_cents: scen_totals[2].round() as i64,
        total_high_cents: scen_totals[DRAWS - 3].round() as i64,
        from_open_cents: from_open.round() as i64,
        beyond_horizon_cents: beyond.round() as i64,
        overall_days_late: (m.overall_mean * 10.0).round() / 10.0,
        pay_dates,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn paid(c: &str, due: &str, paid: &str) -> PaidInvoice {
        PaidInvoice { customer_id: c.into(), product_line: None, due_date: due.into(), paid_date: paid.into(), disputed: false, short_share: 0.0 }
    }

    #[test]
    fn late_customer_pays_later_than_prompt_one() {
        let mut h = Vec::new();
        for i in 0..20 {
            let due = NaiveDate::from_ymd_opt(2026, 1, 1).unwrap() + chrono::Duration::days(i * 7);
            h.push(paid("LATE", &due.to_string(), &(due + chrono::Duration::days(30)).to_string()));
            h.push(paid("PROMPT", &due.to_string(), &due.to_string()));
        }
        let open = vec![
            OpenInvoice { invoice_id: "A".into(), customer_id: "LATE".into(), product_line: None, due_date: "2026-12-20".into(), open_cents: 100_00, disputed: false, promise_date: None, default_probability: 0.0 },
            OpenInvoice { invoice_id: "B".into(), customer_id: "PROMPT".into(), product_line: None, due_date: "2026-12-20".into(), open_cents: 100_00, disputed: false, promise_date: None, default_probability: 0.0 },
        ];
        let r = forecast(&ForecastRequest { as_of: "2026-12-19".into(), weeks: 13, history: h, open, run_rates: vec![], promise_stats: vec![] }).unwrap();
        let a = r.pay_dates.iter().find(|p| p.invoice_id == "A").unwrap();
        let b = r.pay_dates.iter().find(|p| p.invoice_id == "B").unwrap();
        assert!(a.expected_days_late > b.expected_days_late + 15, "{} vs {}", a.expected_days_late, b.expected_days_late);
        assert_eq!(r.total_expected_cents, 200_00);
    }

    #[test]
    fn default_allowance_and_promises() {
        let h: Vec<_> = (0..10).map(|i| paid("C", "2026-01-01", &format!("2026-01-{:02}", 1 + i))).collect();
        let open = vec![OpenInvoice { invoice_id: "X".into(), customer_id: "C".into(), product_line: None, due_date: "2026-10-01".into(),
            open_cents: 1000_00, disputed: false, promise_date: Some("2027-01-05".into()), default_probability: 0.1 }];
        let r = forecast(&ForecastRequest { as_of: "2026-12-19".into(), weeks: 13, history: h, open,
            run_rates: vec![], promise_stats: vec![CustomerPromiseStats { customer_id: "C".into(), keep_rate: 1.0 }] }).unwrap();
        // 79 days overdue: allowance 0.1 * (1 + 79/90) = 0.1878
        assert!(r.total_expected_cents < 1000_00 && r.total_expected_cents > 800_00);
        assert_eq!(r.pay_dates[0].expected_date, "2027-01-05");
    }

    #[test]
    fn quantiles_are_ordered() {
        let q = quantiles(&[5.0, 1.0, 3.0, 2.0, 4.0]);
        assert!(q.windows(2).all(|w| w[0] <= w[1]));
        assert!(q[0] >= 1.0 && q[DRAWS - 1] <= 5.0);
    }
}
