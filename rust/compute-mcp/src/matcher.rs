//! Deterministic cash-application matcher. No LLM, no floats.
//! Decomposes one payment into invoice applications and deductions,
//! classifies the exception and scores confidence.
use crate::edi820::{Adjustment, RemittanceLine};
use schemars::JsonSchema;
use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema)]
pub struct OpenItem {
    pub invoice_id: String,
    pub customer_id: String,
    pub open_cents: i64,
    /// Value before GST, for TDS (194Q/194C/194J are on the value excluding GST). Defaults to open_cents.
    #[serde(default)]
    pub taxable_cents: Option<i64>,
    #[serde(default)]
    pub currency: Option<String>,
}

/// Context beyond the remittance that helps explain a payment.
#[derive(Debug, Clone, Default, Serialize, Deserialize, JsonSchema)]
pub struct PaymentContext {
    /// Payment currency; open items in other currencies are ignored.
    #[serde(default)]
    pub currency: Option<String>,
    /// Bank narration / UPI note / unstructured remittance: invoice numbers in it are used as references.
    #[serde(default)]
    pub narrative: String,
    /// Bank charges the banks took out on the way (SWIFT SHA/BEN, camt Chrgs).
    #[serde(default)]
    pub charges_cents: i64,
    /// TDS rates this customer may withhold, in basis points (10 = 0.1% under 194Q, 100 / 200 under 194C, 1000 under 194J).
    #[serde(default)]
    pub tds_rates_bps: Vec<i64>,
}

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema, PartialEq)]
pub struct Application {
    pub invoice_id: String,
    pub applied_cents: i64,
    pub deduction_cents: i64,
    pub reason_code: Option<String>,
    /// exact | transposed | amount
    pub match_method: String,
    /// The deduction split by reason (TDS goes to tax credit, the rest to Deductions).
    #[serde(default)]
    pub adjustments: Vec<Adjustment>,
    /// Bank charges taken in transit, written off to expense (not the customer's deduction).
    #[serde(default)]
    pub bank_charges_cents: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema)]
pub struct MatchResult {
    pub applications: Vec<Application>,
    /// clean | short_pay | partial | overpayment | no_remittance | unmatched
    pub exception_type: String,
    pub unapplied_cents: i64,
    pub deduction_total_cents: i64,
    pub confidence: f64,
    pub notes: Vec<String>,
}

/// True if `a` and `b` differ by one swap of two adjacent characters.
fn is_adjacent_transposition(a: &str, b: &str) -> bool {
    let (a, b): (Vec<char>, Vec<char>) = (a.chars().collect(), b.chars().collect());
    if a.len() != b.len() {
        return false;
    }
    let diffs: Vec<usize> = (0..a.len()).filter(|&i| a[i] != b[i]).collect();
    diffs.len() == 2 && diffs[1] == diffs[0] + 1 && a[diffs[0]] == b[diffs[1]] && a[diffs[1]] == b[diffs[0]]
}

/// Smallest subset (up to 4 items) of open items summing exactly to `target`.
fn subset_sum(items: &[OpenItem], target: i64) -> Option<Vec<usize>> {
    let n = items.len().min(25);
    let mut best: Option<Vec<usize>> = None;
    fn go(items: &[OpenItem], n: usize, start: usize, left: i64, pick: &mut Vec<usize>, best: &mut Option<Vec<usize>>) {
        if left == 0 && !pick.is_empty() {
            if best.as_ref().is_none_or(|b| pick.len() < b.len()) {
                *best = Some(pick.clone());
            }
            return;
        }
        if pick.len() == 4 || left < 0 {
            return;
        }
        for i in start..n {
            pick.push(i);
            go(items, n, i + 1, left - items[i].open_cents, pick, best);
            pick.pop();
        }
    }
    go(items, n, 0, target, &mut Vec::new(), &mut best);
    best
}

/// TDS on a taxable value, rounded to the nearest rupee (Income-tax Act s.288B).
pub fn tds(taxable_cents: i64, rate_bps: i64) -> i64 {
    let paise = (taxable_cents as i128 * rate_bps as i128 + 5_000) / 10_000;
    (((paise + 50) / 100) * 100) as i64
}

fn alnum(s: &str) -> String {
    s.chars().filter(|c| c.is_ascii_alphanumeric()).collect::<String>().to_ascii_uppercase()
}

/// Build remittance lines from invoice numbers quoted in the narration (common for NEFT/RTGS/UPI in India,
/// where no separate remittance advice is sent). Each referenced invoice is assumed paid in full, less TDS
/// at one of the customer's rates if that is what makes the amounts agree.
fn lines_from_references(amount: i64, ctx: &PaymentContext, open: &[OpenItem]) -> Option<(Vec<RemittanceLine>, String)> {
    let text = alnum(&ctx.narrative);
    if text.is_empty() {
        return None;
    }
    let refd: Vec<&OpenItem> = open.iter().filter(|o| text.contains(&alnum(&o.invoice_id))).collect();
    if refd.is_empty() {
        return None;
    }
    let full: i64 = refd.iter().map(|o| o.open_cents).sum();
    let mk = |rate: Option<i64>| -> Vec<RemittanceLine> {
        refd.iter().map(|o| {
            let t = rate.map(|r| tds(o.taxable_cents.unwrap_or(o.open_cents), r)).unwrap_or(0);
            RemittanceLine {
                invoice_ref: o.invoice_id.clone(), paid_cents: o.open_cents - t, invoice_amount_cents: o.open_cents,
                adjustments: if t > 0 { vec![Adjustment { amount_cents: t, reason_code: format!("TDS@{}", rate.unwrap()) }] } else { vec![] },
            }
        }).collect()
    };
    if full == amount {
        return Some((mk(None), format!("invoice number(s) {} quoted in the bank narration", refd.iter().map(|o| o.invoice_id.as_str()).collect::<Vec<_>>().join(", "))));
    }
    for &r in &ctx.tds_rates_bps {
        let l = mk(Some(r));
        if l.iter().map(|x| x.paid_cents).sum::<i64>() == amount {
            return Some((l, format!("invoice number(s) quoted in the narration; payment is net of TDS at {}%", r as f64 / 100.0)));
        }
    }
    if ctx.charges_cents > 0 && full - amount == ctx.charges_cents {
        // Paid in full by the payer; the banks took their charges on the way. Booked as bank charges below.
        return Some((mk(None), "invoice number(s) quoted in the payment details; bank charges deducted in transit".into()));
    }
    if refd.len() == 1 && amount < full {
        // One invoice named, less than its balance and not explained by TDS: a partial payment.
        let o = refd[0];
        return Some((vec![RemittanceLine { invoice_ref: o.invoice_id.clone(), paid_cents: amount, invoice_amount_cents: o.open_cents, adjustments: vec![] }],
            format!("{} quoted in the narration; pays less than its balance", o.invoice_id)));
    }
    None
}

/// Smallest subset whose open amounts, less TDS at `rate` on each, sum to `target`.
fn subset_sum_net(items: &[OpenItem], target: i64, rate: i64) -> Option<Vec<usize>> {
    let net: Vec<OpenItem> = items.iter().map(|o| OpenItem { open_cents: o.open_cents - tds(o.taxable_cents.unwrap_or(o.open_cents), rate), ..o.clone() }).collect();
    subset_sum(&net, target)
}

#[allow(dead_code)]
pub fn match_payment(amount_cents: i64, lines: &[RemittanceLine], open: &[OpenItem]) -> MatchResult {
    match_payment_ctx(amount_cents, lines, open, &PaymentContext::default())
}

pub fn match_payment_ctx(amount_cents: i64, lines_in: &[RemittanceLine], open_in: &[OpenItem], ctx: &PaymentContext) -> MatchResult {
    let open: Vec<OpenItem> = open_in.iter().filter(|o| match (&ctx.currency, &o.currency) {
        (Some(a), Some(b)) => a.eq_ignore_ascii_case(b),
        _ => true,
    }).cloned().collect();
    let open = open.as_slice();
    let mut notes = Vec::new();
    let mut from_reference = false;
    let owned_lines;
    let lines: &[RemittanceLine] = if lines_in.is_empty() {
        match lines_from_references(amount_cents, ctx, open) {
            Some((l, note)) => { notes.push(note); from_reference = true; owned_lines = l; &owned_lines }
            None => lines_in,
        }
    } else { lines_in };
    let mut apps = Vec::new();
    let mut confidence: f64 = if from_reference { 0.95 } else { 0.99 };
    let mut unresolved = 0;
    let mut used = std::collections::HashSet::new();

    if lines.is_empty() {
        // No remittance: try to explain the payment by amount alone.
        let found = subset_sum(open, amount_cents).map(|i| (i, None)).or_else(|| {
            ctx.tds_rates_bps.iter().find_map(|&r| subset_sum_net(open, amount_cents, r).map(|i| (i, Some(r))))
        });
        match found {
            Some((idx, rate)) => {
                for i in idx {
                    let t = rate.map(|r| tds(open[i].taxable_cents.unwrap_or(open[i].open_cents), r)).unwrap_or(0);
                    apps.push(Application {
                        invoice_id: open[i].invoice_id.clone(),
                        applied_cents: open[i].open_cents - t,
                        deduction_cents: t,
                        reason_code: rate.map(|r| format!("TDS@{r}")),
                        match_method: "amount".into(),
                        adjustments: rate.filter(|_| t > 0).map(|r| vec![Adjustment { amount_cents: t, reason_code: format!("TDS@{r}") }]).unwrap_or_default(),
                        bank_charges_cents: 0,
                    });
                }
                confidence = 0.80;
                notes.push(match rate {
                    None => "no remittance; matched on amount only".into(),
                    Some(r) => format!("no remittance; matched on amount net of TDS at {}%", r as f64 / 100.0),
                });
            }
            None => {
                notes.push("no remittance and no combination of open items equals the payment".into());
                return MatchResult {
                    applications: vec![],
                    exception_type: "unmatched".into(),
                    unapplied_cents: amount_cents,
                    deduction_total_cents: 0,
                    confidence: 0.2,
                    notes,
                };
            }
        }
    }

    for line in lines {
        let exact = open.iter().find(|o| o.invoice_id == line.invoice_ref && !used.contains(&o.invoice_id));
        let (item, method) = match exact {
            Some(o) => (Some(o), "exact"),
            None => {
                let t = open.iter().find(|o| {
                    !used.contains(&o.invoice_id)
                        && is_adjacent_transposition(&o.invoice_id, &line.invoice_ref)
                        && o.open_cents == line.invoice_amount_cents
                });
                if let Some(o) = t {
                    notes.push(format!("remittance ref {} corrected to {} (adjacent digits swapped, amount agrees)", line.invoice_ref, o.invoice_id));
                    confidence -= 0.04;
                }
                (t, "transposed")
            }
        };
        let Some(item) = item else {
            unresolved += 1;
            notes.push(format!("remittance ref {} not found among open items", line.invoice_ref));
            continue;
        };
        used.insert(item.invoice_id.clone());
        let deduction: i64 = line.adjustments.iter().map(|a| a.amount_cents).sum();
        if line.paid_cents + deduction > item.open_cents {
            notes.push(format!("{}: paid plus deductions exceed the open balance", item.invoice_id));
            confidence -= 0.2;
        }
        let reason = match line.adjustments.as_slice() {
            [] => None,
            [one] => Some(one.reason_code.clone()),
            many => Some(many.iter().map(|a| a.reason_code.as_str()).collect::<Vec<_>>().join("+")),
        };
        apps.push(Application {
            invoice_id: item.invoice_id.clone(),
            applied_cents: line.paid_cents,
            deduction_cents: deduction,
            reason_code: reason,
            match_method: method.into(),
            adjustments: line.adjustments.clone(),
            bank_charges_cents: 0,
        });
    }

    let mut applied: i64 = apps.iter().map(|a| a.applied_cents).sum();
    if ctx.charges_cents > 0 && applied - amount_cents == ctx.charges_cents {
        // The remittance promised more than arrived, by exactly the bank charges: book them, don't chase the customer.
        if let Some(a) = apps.iter_mut().max_by_key(|a| a.applied_cents) {
            a.applied_cents -= ctx.charges_cents;
            a.bank_charges_cents += ctx.charges_cents;
            notes.push(format!("{} cents of bank charges deducted in transit, booked to bank charges on {}", ctx.charges_cents, a.invoice_id));
            applied -= ctx.charges_cents;
        }
    }
    let deductions: i64 = apps.iter().map(|a| a.deduction_cents).sum();
    let unapplied = amount_cents - applied;
    let charges: i64 = apps.iter().map(|a| a.bank_charges_cents).sum();
    let only_tds = deductions > 0 && apps.iter().flat_map(|a| a.adjustments.iter()).all(|x| x.reason_code.starts_with("TDS"));
    let partial = apps.iter().any(|a| {
        a.deduction_cents == 0 && open.iter().any(|o| o.invoice_id == a.invoice_id && a.applied_cents < o.open_cents)
    });

    let exception_type = if unresolved > 0 || apps.is_empty() {
        confidence = confidence.min(0.4);
        "unmatched"
    } else if unapplied > 0 {
        notes.push(format!("{unapplied} cents more than the remittance explains; hold on account"));
        confidence -= 0.15;
        "overpayment"
    } else if unapplied < 0 {
        confidence = 0.3;
        "unmatched"
    } else if lines.is_empty() {
        "no_remittance"
    } else if only_tds {
        "tds_withheld"
    } else if deductions > 0 {
        "short_pay"
    } else if charges > 0 {
        "bank_charges"
    } else if partial {
        "partial"
    } else {
        "clean"
    };

    MatchResult {
        applications: apps,
        exception_type: exception_type.into(),
        unapplied_cents: unapplied.max(0),
        deduction_total_cents: deductions,
        confidence: (confidence.clamp(0.0, 1.0) * 100.0).round() / 100.0,
        notes,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn oi(id: &str, c: i64) -> OpenItem {
        OpenItem { invoice_id: id.into(), customer_id: "C".into(), open_cents: c, taxable_cents: None, currency: None }
    }
    fn oit(id: &str, c: i64, taxable: i64) -> OpenItem {
        OpenItem { taxable_cents: Some(taxable), ..oi(id, c) }
    }

    #[test]
    fn tds_rounding() {
        assert_eq!(tds(10_000_000, 10), 10_000);   // 0.1% of 1,00,000.00 = 100.00
        assert_eq!(tds(9_999_900, 10), 10_000);    // 99.999 -> 100
        assert_eq!(tds(1_234_500, 200), 24_700);   // 2% of 12,345.00 = 246.90 -> 247
    }

    #[test]
    fn narration_reference_net_of_tds() {
        // 1,18,000 incl. 18% GST on 1,00,000; 194Q 0.1% on 1,00,000 = 100; customer pays 1,17,900 by NEFT
        let open = [oit("INV-IN-1001", 11_800_000, 10_000_000), oi("INV-IN-1009", 500_000)];
        let ctx = PaymentContext { narrative: "NEFT-HDFCN520261215-KIRANA MART-INV-IN-1001".into(), tds_rates_bps: vec![10, 100], ..Default::default() };
        let r = match_payment_ctx(11_790_000, &[], &open, &ctx);
        assert_eq!(r.exception_type, "tds_withheld");
        assert_eq!(r.applications[0].deduction_cents, 10_000);
        assert_eq!(r.applications[0].reason_code.as_deref(), Some("TDS@10"));
        assert!(r.confidence >= 0.9);
    }

    #[test]
    fn narration_reference_clean() {
        let open = [oi("INV-IN-1003", 2_500_000)];
        let ctx = PaymentContext { narrative: "UPI/634912345678/shree@okicici/INV-IN-1003".into(), ..Default::default() };
        let r = match_payment_ctx(2_500_000, &[], &open, &ctx);
        assert_eq!(r.exception_type, "clean");
        assert_eq!(r.applications[0].match_method, "exact");
    }

    #[test]
    fn swift_bank_charges() {
        let open = [oi("INV-US-2002", 1_000_000)];
        let ctx = PaymentContext { charges_cents: 2500, currency: Some("USD".into()), ..Default::default() };
        let r = match_payment_ctx(997_500, &[rl("INV-US-2002", 1_000_000, 1_000_000, &[])], &open, &ctx);
        assert_eq!(r.exception_type, "bank_charges");
        assert_eq!(r.applications[0].applied_cents, 997_500);
        assert_eq!(r.applications[0].bank_charges_cents, 2500);
        assert_eq!(r.unapplied_cents, 0);
    }

    #[test]
    fn reference_with_bank_charges() {
        let open = [oi("INV-EX-3001", 1_000_000)];
        let ctx = PaymentContext { narrative: "INV-EX-3001".into(), charges_cents: 2500, ..Default::default() };
        let r = match_payment_ctx(997_500, &[], &open, &ctx);
        assert_eq!(r.exception_type, "bank_charges");
        assert_eq!(r.applications[0].bank_charges_cents, 2500);
    }

    #[test]
    fn amount_only_net_of_tds_is_not_auto() {
        let open = [oit("A", 11_800_000, 10_000_000), oi("B", 300_000)];
        let ctx = PaymentContext { tds_rates_bps: vec![10], ..Default::default() };
        let r = match_payment_ctx(11_790_000, &[], &open, &ctx);
        assert_eq!(r.exception_type, "no_remittance");
        assert_eq!(r.applications[0].deduction_cents, 10_000);
    }

    #[test]
    fn other_currency_items_are_ignored() {
        let open = [OpenItem { currency: Some("INR".into()), ..oi("A", 1000) }];
        let ctx = PaymentContext { currency: Some("USD".into()), ..Default::default() };
        assert_eq!(match_payment_ctx(1000, &[], &open, &ctx).exception_type, "unmatched");
    }
    fn rl(id: &str, paid: i64, inv: i64, adx: &[(i64, &str)]) -> RemittanceLine {
        RemittanceLine {
            invoice_ref: id.into(),
            paid_cents: paid,
            invoice_amount_cents: inv,
            adjustments: adx.iter().map(|(a, r)| Adjustment { amount_cents: *a, reason_code: r.to_string() }).collect(),
        }
    }

    #[test]
    fn transposition() {
        assert!(is_adjacent_transposition("INV-10234", "INV-10324"));
        assert!(!is_adjacent_transposition("INV-10234", "INV-10235"));
    }

    #[test]
    fn clean_match() {
        let r = match_payment(1000, &[rl("A1", 1000, 1000, &[])], &[oi("A1", 1000)]);
        assert_eq!(r.exception_type, "clean");
        assert!(r.confidence >= 0.95);
    }

    #[test]
    fn short_pay_with_transposed_ref() {
        let open = [oi("INV-10234", 5000), oi("INV-20000", 3000)];
        let lines = [rl("INV-10324", 4500, 5000, &[(500, "PROMO")]), rl("INV-20000", 3000, 3000, &[])];
        let r = match_payment(7500, &lines, &open);
        assert_eq!(r.exception_type, "short_pay");
        assert_eq!(r.deduction_total_cents, 500);
        assert_eq!(r.applications[0].invoice_id, "INV-10234");
        assert_eq!(r.applications[0].match_method, "transposed");
    }

    #[test]
    fn amount_only() {
        let open = [oi("A", 100), oi("B", 250), oi("C", 400)];
        let r = match_payment(650, &[], &open);
        assert_eq!(r.applications.len(), 2);
        assert!(r.confidence < 0.9);
    }

    #[test]
    fn unmatched() {
        let r = match_payment(999, &[], &[oi("A", 100)]);
        assert_eq!(r.exception_type, "unmatched");
    }
}
