//! Customer health scorecards: churn risk, credit (payment) risk, and the decision on a customer's next order.
//!
//! These are transparent scorecards, not a trained model: every score comes with the signals that drove it, in plain
//! words, and a recommended action. The weights are a starting point; once a tenant has enough history, the same
//! features feed a trained model (exported to ONNX and served here), and the scorecard stays as the explanation.

use schemars::JsonSchema;
use serde::{Deserialize, Serialize};

/// What the ledger says about one customer, computed in SQL by erp-ar `get_customer_features`. Money in minor units
/// of `currency` (the tenant's base currency).
#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema)]
pub struct CustomerFeatures {
    pub customer_id: String,
    pub currency: String,
    /// Order value per month, oldest first, ending with the current month (normally 12 values).
    pub monthly_orders_cents: Vec<i64>,
    pub orders_12m: i64,
    pub days_since_last_order: Option<i64>,
    /// Typical gap between orders (median, days) over the last 12 months.
    pub median_order_gap_days: Option<f64>,
    /// Average days from invoice to payment for invoices paid in the last 90 days, and in the 9 months before.
    pub avg_days_to_pay_recent: Option<f64>,
    pub avg_days_to_pay_prior: Option<f64>,
    /// Average days paid after the due date (0 if on time) for invoices paid in the last 90 days.
    pub avg_days_late_recent: Option<f64>,
    pub invoices_12m: i64,
    pub open_cents: i64,
    pub overdue_cents: i64,
    pub overdue_60_cents: i64,
    pub overdue_90_cents: i64,
    pub deductions_12m: i64,
    pub deductions_12m_cents: i64,
    pub credit_limit_cents: Option<i64>,
    /// Orders approved or waiting for credit but not yet invoiced.
    pub pending_orders_cents: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema, PartialEq)]
pub struct Signal {
    /// Machine-readable code, e.g. order_gap, volume_decline, paying_slower, overdue_60.
    pub code: String,
    /// What it means, in a sentence.
    pub detail: String,
    /// Contribution to the score's log-odds.
    pub weight: f64,
}

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema)]
pub struct Health {
    pub customer_id: String,
    pub churn_score: f64,
    pub churn_band: String,
    pub churn_signals: Vec<Signal>,
    pub credit_score: f64,
    pub credit_band: String,
    pub credit_signals: Vec<Signal>,
    pub revenue_12m_cents: i64,
    /// open + pending orders
    pub exposure_cents: i64,
    /// What to do about it, most useful first.
    pub actions: Vec<String>,
}

fn sigmoid(x: f64) -> f64 {
    1.0 / (1.0 + (-x).exp())
}
fn clamp01(x: f64) -> f64 {
    x.clamp(0.0, 1.0)
}
fn band(p: f64, medium: f64, high: f64) -> String {
    if p >= high { "high" } else if p >= medium { "medium" } else { "low" }.into()
}
fn pct(x: f64) -> String {
    format!("{:.0}%", x * 100.0)
}

pub fn health(f: &CustomerFeatures) -> Health {
    let revenue: i64 = f.monthly_orders_cents.iter().sum();
    let exposure = f.open_cents + f.pending_orders_cents;

    // Each signal adds a continuous weight to a logistic score, so customers are ranked even when no rule "fires";
    // only signals with a weight of 0.25 or more are listed as reasons.
    fn add(v: &mut Vec<Signal>, total: &mut f64, code: &str, detail: String, weight: f64) {
        if weight > 0.0 {
            *total += weight;
            if weight >= 0.25 {
                v.push(Signal { code: code.into(), detail, weight: (weight * 100.0).round() / 100.0 });
            }
        }
    }

    // ---------- churn: is this customer drifting away? ----------
    let mut cs: Vec<Signal> = Vec::new();
    let mut ct = 0.0;
    let m = &f.monthly_orders_cents;
    let n = m.len();
    let avg = |s: &[i64]| if s.is_empty() { 0.0 } else { s.iter().sum::<i64>() as f64 / s.len() as f64 };
    if n >= 6 && revenue > 0 {
        let recent = avg(&m[n - 3..]);
        let prior = avg(&m[..n - 3]);
        if prior > 0.0 {
            let decline = clamp01(1.0 - recent / prior);
            add(&mut cs, &mut ct, "volume_decline",
                format!("orders in the last 3 months are {} below the monthly average before that", pct(decline)),
                4.0 * (decline - 0.1).max(0.0));
        }
        // the slide inside the last 3 months: the latest month against the two before it
        let two = avg(&m[n - 3..n - 1]);
        if two > 0.0 {
            let drop = clamp01(1.0 - m[n - 1] as f64 / two);
            add(&mut cs, &mut ct, "latest_month_drop",
                format!("the last 30 days are {} below the two months before", pct(drop)),
                1.5 * (drop - 0.2).max(0.0));
        }
    }
    if let (Some(days), Some(gap)) = (f.days_since_last_order, f.median_order_gap_days) {
        let ratio = days as f64 / gap.max(5.0);
        add(&mut cs, &mut ct, "order_gap",
            format!("no order for {days} days; this customer usually orders every {gap:.0} days"),
            (0.8 * (ratio - 1.2)).clamp(0.0, 4.0));
    } else if f.orders_12m == 0 {
        add(&mut cs, &mut ct, "no_orders", "no orders in the last 12 months".into(), 5.0);
    }
    if let (Some(r), Some(p)) = (f.avg_days_to_pay_recent, f.avg_days_to_pay_prior) {
        add(&mut cs, &mut ct, "paying_slower", format!("pays in {r:.0} days now, against {p:.0} days before"),
            (0.04 * (r - p - 4.0)).clamp(0.0, 1.0));
    }
    if f.invoices_12m > 0 {
        let rate = f.deductions_12m as f64 / f.invoices_12m as f64;
        add(&mut cs, &mut ct, "deductions",
            format!("short-paid {} of invoices in 12 months ({} deductions)", pct(rate), f.deductions_12m),
            (5.0 * (rate - 0.07)).clamp(0.0, 1.5));
    }
    let churn_score = sigmoid(-3.0 + ct);

    // ---------- credit: will the next invoices be paid on time? ----------
    // A customer who has always paid 25 days late is priced in; a customer who has started paying later is the risk,
    // so the change in payment time weighs more than the level.
    let mut rs: Vec<Signal> = Vec::new();
    let mut rt = 0.0;
    if f.open_cents > 0 {
        let share = f.overdue_cents as f64 / f.open_cents as f64;
        add(&mut rs, &mut rt, "overdue", format!("{} of the open balance is past due", pct(share)), 1.2 * (share - 0.2).max(0.0));
        if f.overdue_60_cents > 0 {
            let s60 = f.overdue_60_cents as f64 / f.open_cents as f64;
            add(&mut rs, &mut rt, "overdue_60", format!("{} of the open balance is over 60 days past due", pct(s60)), 1.0 + 2.0 * s60);
        }
        if f.overdue_90_cents > 0 {
            add(&mut rs, &mut rt, "overdue_90", "has invoices over 90 days past due".into(), 1.0);
        }
    }
    if let Some(late) = f.avg_days_late_recent {
        add(&mut rs, &mut rt, "pays_late", format!("recent invoices paid {late:.0} days after the due date on average"),
            (0.03 * (late - 5.0)).clamp(0.0, 1.0));
    }
    if let (Some(r), Some(p)) = (f.avg_days_to_pay_recent, f.avg_days_to_pay_prior) {
        add(&mut rs, &mut rt, "paying_slower", format!("payment time up from {p:.0} to {r:.0} days"),
            (0.09 * (r - p - 3.0)).clamp(0.0, 3.0));
    }
    if let Some(limit) = f.credit_limit_cents.filter(|l| *l > 0) {
        let util = exposure as f64 / limit as f64;
        add(&mut rs, &mut rt, "limit_used", format!("exposure is {} of the credit limit", pct(util)), (2.0 * (util - 0.85)).clamp(0.0, 1.5));
    }
    let credit_score = sigmoid(-3.2 + rt);

    let churn_band = band(churn_score, 0.3, 0.6);
    let credit_band = band(credit_score, 0.25, 0.55);
    let has = |v: &Vec<Signal>, c: &str| v.iter().any(|s| s.code == c);

    let mut actions = Vec::new();
    if credit_band == "high" && f.overdue_60_cents > 0 {
        actions.push("Collect the 60+ day balance before shipping more; put new orders on credit hold".into());
    }
    if churn_band != "low" {
        if has(&cs, "deductions") {
            actions.push("Resolve open deductions quickly: disputes are a common reason customers drift away".into());
        }
        if has(&cs, "order_gap") || has(&cs, "volume_decline") {
            actions.push("Ask the account manager to call this week: orders have dropped".into());
        }
        if credit_score < 0.12 && revenue > 0 {
            actions.push("Offer an early-payment discount or volume scheme: this customer pays reliably".into());
        }
    }
    if credit_band == "medium" && has(&rs, "pays_late") {
        actions.push("Send reminders 5 days before due dates and offer UPI or virtual-account payment".into());
    }
    if has(&rs, "limit_used") && credit_band == "low" {
        actions.push("Review the credit limit: the customer is using most of it and pays on time".into());
    }
    if actions.is_empty() {
        actions.push("No action needed".into());
    }

    Health {
        customer_id: f.customer_id.clone(),
        churn_score: (churn_score * 1000.0).round() / 1000.0,
        churn_band,
        churn_signals: cs,
        credit_score: (credit_score * 1000.0).round() / 1000.0,
        credit_band,
        credit_signals: rs,
        revenue_12m_cents: revenue,
        exposure_cents: exposure,
        actions,
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema)]
pub struct OrderDecision {
    /// approve | approve_with_conditions | hold | prepay
    pub decision: String,
    pub order_cents: i64,
    pub exposure_after_cents: i64,
    pub credit_limit_cents: Option<i64>,
    /// Limit minus exposure after this order (negative when over).
    pub headroom_cents: Option<i64>,
    pub credit_score: f64,
    pub credit_band: String,
    pub reasons: Vec<String>,
    pub conditions: Vec<String>,
}

/// Decide on a new order of `order_cents`, given the customer's features (pending orders already exclude this one).
pub fn assess_order(f: &CustomerFeatures, order_cents: i64) -> OrderDecision {
    let h = health(f);
    let exposure_after = h.exposure_cents + order_cents;
    let limit = f.credit_limit_cents.filter(|l| *l > 0);
    let headroom = limit.map(|l| l - exposure_after);
    let mut reasons: Vec<String> = h.credit_signals.iter().map(|s| s.detail.clone()).collect();
    let mut conditions = Vec::new();
    let over = headroom.map(|x| x < 0).unwrap_or(false);
    // a customer who pays on time may go up to 50% over the limit (the limit is often stale for a growing customer);
    // anyone else only 20%
    // "pays on time": low credit risk and no sign of late payment (an overdue balance or slower payments)
    let pays_on_time = h.credit_band == "low"
        && !h.credit_signals.iter().any(|s| s.code == "overdue" || s.code == "paying_slower" || s.code == "pays_late");
    let tolerance = if pays_on_time { 1.5 } else { 1.2 };
    let over_by_much = match limit {
        Some(l) => exposure_after as f64 > l as f64 * tolerance,
        None => false,
    };
    // suggested limit: three months of recent business, rounded to a lakh (or 1,000 in other currencies)
    let m = &f.monthly_orders_cents;
    let recent_monthly = if m.len() >= 3 { m[m.len() - 3..].iter().sum::<i64>() / 3 } else { 0 };
    let unit: i64 = if f.currency == "INR" { 1_00_000_00 } else { 1_000_00 };
    let suggested = ((recent_monthly * 3).max(exposure_after) + unit - 1) / unit * unit;

    let decision = if f.overdue_90_cents > 0 || (h.credit_band == "high" && f.overdue_60_cents > 0) {
        reasons.insert(0, "seriously overdue balance outstanding".into());
        conditions.push("Release when the 60+ day balance is paid".into());
        "hold"
    } else if h.credit_band == "high" {
        conditions.push("Ask for payment in advance (UPI or RTGS) before dispatch".into());
        "prepay"
    } else if over && (over_by_much || !pays_on_time) {
        reasons.insert(0, format!("this order takes exposure past the credit limit by {}", fmt(-headroom.unwrap(), &f.currency)));
        if pays_on_time {
            conditions.push(format!("Pays on time: ask a credit manager to raise the limit to {} and release", fmt(suggested, &f.currency)));
        } else {
            conditions.push("Ask for part-payment of the excess, or have a credit manager raise the limit".into());
        }
        "hold"
    } else if over {
        reasons.insert(0, "over the credit limit, but the customer pays on time".into());
        conditions.push(format!("One-off excess of {} approved; raise the limit to {}", fmt(-headroom.unwrap(), &f.currency), fmt(suggested, &f.currency)));
        "approve_with_conditions"
    } else if h.credit_band == "medium" {
        conditions.push("Ship, and collect the overdue balance with this order's invoice".into());
        "approve_with_conditions"
    } else {
        if reasons.is_empty() {
            reasons.push("pays on time and is within the credit limit".into());
        }
        "approve"
    };

    OrderDecision {
        decision: decision.into(),
        order_cents,
        exposure_after_cents: exposure_after,
        credit_limit_cents: limit,
        headroom_cents: headroom,
        credit_score: h.credit_score,
        credit_band: h.credit_band,
        reasons,
        conditions,
    }
}

fn fmt(minor: i64, ccy: &str) -> String {
    let s = if ccy == "INR" { crate::money::format_inr(minor) } else { crate::money::format_grouped(minor, crate::money::exponent(ccy)) };
    match ccy {
        "INR" => format!("₹{s}"),
        "USD" => format!("${s}"),
        "EUR" => format!("€{s}"),
        "GBP" => format!("£{s}"),
        _ => format!("{ccy} {s}"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn steady() -> CustomerFeatures {
        CustomerFeatures {
            customer_id: "C1".into(),
            currency: "INR".into(),
            monthly_orders_cents: vec![10_00_000_00; 12],
            orders_12m: 24,
            days_since_last_order: Some(10),
            median_order_gap_days: Some(15.0),
            avg_days_to_pay_recent: Some(31.0),
            avg_days_to_pay_prior: Some(30.0),
            avg_days_late_recent: Some(1.0),
            invoices_12m: 24,
            open_cents: 10_00_000_00,
            overdue_cents: 0,
            overdue_60_cents: 0,
            overdue_90_cents: 0,
            deductions_12m: 1,
            deductions_12m_cents: 10_000_00,
            credit_limit_cents: Some(30_00_000_00),
            pending_orders_cents: 0,
        }
    }

    #[test]
    fn steady_customer_is_low_risk_and_approved() {
        let h = health(&steady());
        assert_eq!(h.churn_band, "low");
        assert_eq!(h.credit_band, "low");
        assert_eq!(assess_order(&steady(), 5_00_000_00).decision, "approve");
    }

    #[test]
    fn churning_customer_is_flagged_with_reasons() {
        let mut f = steady();
        f.monthly_orders_cents = vec![10_00_000_00, 10_00_000_00, 10_00_000_00, 10_00_000_00, 10_00_000_00, 9_00_000_00, 9_00_000_00, 8_00_000_00, 7_00_000_00, 3_00_000_00, 1_00_000_00, 0];
        f.days_since_last_order = Some(55);
        let h = health(&f);
        assert_eq!(h.churn_band, "high", "{h:?}");
        assert!(h.churn_signals.iter().any(|s| s.code == "volume_decline"));
        assert!(h.churn_signals.iter().any(|s| s.code == "order_gap"));
        assert!(h.actions.iter().any(|a| a.contains("call")));
    }

    #[test]
    fn deteriorating_payer_gets_held() {
        let mut f = steady();
        f.avg_days_to_pay_recent = Some(75.0);
        f.avg_days_late_recent = Some(40.0);
        f.overdue_cents = 8_00_000_00;
        f.overdue_60_cents = 4_00_000_00;
        f.overdue_90_cents = 1_00_000_00;
        let d = assess_order(&f, 2_00_000_00);
        assert_eq!(d.decision, "hold");
        assert_eq!(d.credit_band, "high");
    }

    #[test]
    fn over_limit_good_payer_gets_conditions_not_a_hold() {
        let mut f = steady();
        f.open_cents = 28_00_000_00;
        let d = assess_order(&f, 4_00_000_00); // 32 lakh against a 30 lakh limit
        assert_eq!(d.decision, "approve_with_conditions");
        assert_eq!(d.headroom_cents, Some(-2_00_000_00));
        let far = assess_order(&f, 20_00_000_00); // 48 lakh: far over
        assert_eq!(far.decision, "hold");
    }

    #[test]
    fn good_payer_over_a_stale_limit_is_not_held_for_a_modest_excess() {
        // grown to ₹20 lakh a month against a limit set at ₹30 lakh
        let mut f = steady();
        f.monthly_orders_cents = vec![20_00_000_00; 12];
        f.open_cents = 30_00_000_00;
        let d = assess_order(&f, 10_00_000_00); // 133% of the limit
        assert_eq!(d.decision, "approve_with_conditions", "{d:?}");
        assert!(d.conditions[0].contains("raise the limit to ₹60,00,000.00"), "{:?}", d.conditions);
        let d = assess_order(&f, 30_00_000_00); // 200%: a person decides, with a suggested limit
        assert_eq!(d.decision, "hold");
        assert!(d.conditions[0].starts_with("Pays on time"), "{:?}", d.conditions);
    }

    #[test]
    fn scores_rank_customers_without_a_rule_firing() {
        let a = health(&steady());
        let mut f = steady();
        f.avg_days_to_pay_recent = Some(36.0); // a little slower, under every listing threshold
        let b = health(&f);
        assert!(b.credit_score > a.credit_score, "{} vs {}", b.credit_score, a.credit_score);
    }
}
