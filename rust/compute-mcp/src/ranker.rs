//! Match ranker: a calibrated gradient-boosted model that scores candidate invoice sets for one payment.
//!
//! The deterministic matcher settles what it can prove (references, exact sums, TDS, bank charges). When it cannot,
//! the candidates (single invoices and sets of up to three of the customer's open items whose total is near the
//! payment) are scored by this model, and the calibrated probability of the best one decides whether it is proposed.
//!
//! Training is in Rust too (`compute-mcp train-ranker`): depth-3 regression trees on the logistic loss (gradient
//! boosting over 32 quantile bins per feature), Platt calibration on a separate fold, and a held-out test fold that
//! reports top-1 accuracy, and accuracy and coverage above the proposal threshold. The training set is generated with
//! the hard cases on purpose (near-equal amounts, partial and transposed references, TDS, bank charges, an old invoice
//! the customer skipped). The trained model ships in models/ranker.json and is compiled into the binary.
use schemars::JsonSchema;
use serde::{Deserialize, Serialize};

pub const FEATURES: [&str; 13] = [
    "rel_gap", "exact", "tds_fit", "charges_fit", "ref_share", "other_ref", "n_invoices", "mean_overdue_months",
    "oldest_first", "transposed_ref", "open_count", "ambiguity", "gap_bucket",
];

#[derive(Clone, Debug, Serialize, Deserialize, JsonSchema)]
pub struct OpenItem {
    pub invoice_id: String,
    pub open_cents: i64,
    #[serde(default)]
    pub taxable_cents: Option<i64>,
    /// YYYY-MM-DD
    #[serde(default)]
    pub due_date: Option<String>,
}

#[derive(Debug, Deserialize, JsonSchema)]
pub struct RankRequest {
    pub amount_cents: i64,
    /// Bank narration and any remittance text.
    #[serde(default)]
    pub narrative: String,
    /// The customer's open items in the payment currency.
    pub open_items: Vec<OpenItem>,
    /// Value date, YYYY-MM-DD (defaults to the newest due date).
    #[serde(default)]
    pub as_of: Option<String>,
    /// How many candidates to return (default 5).
    #[serde(default)]
    pub top: Option<usize>,
}

#[derive(Debug, Serialize, JsonSchema)]
pub struct RankedCandidate {
    pub invoice_ids: Vec<String>,
    pub total_cents: i64,
    pub gap_cents: i64,
    /// exact | tds | bank_charges | short | over
    pub kind: String,
    /// Calibrated probability that this is the set the customer paid.
    pub probability: f64,
}

#[derive(Debug, Serialize, JsonSchema)]
pub struct RankResult {
    pub candidates: Vec<RankedCandidate>,
    pub model_version: String,
    /// Probability at or above which the best candidate may be proposed (from the held-out test).
    pub proposal_threshold: f64,
}

// ---------- the model ----------
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Node { pub f: i32, pub thr: f64, pub left: u32, pub right: u32, pub value: f64 }
#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Model {
    pub version: String,
    pub features: Vec<String>,
    pub base: f64,
    pub learning_rate: f64,
    pub trees: Vec<Vec<Node>>,
    pub platt_a: f64,
    pub platt_b: f64,
    pub proposal_threshold: f64,
    pub metrics: serde_json::Value,
}

impl Model {
    pub fn raw(&self, x: &[f64]) -> f64 {
        let mut s = self.base;
        for t in &self.trees {
            let mut i = 0usize;
            loop {
                let n = &t[i];
                if n.f < 0 { s += self.learning_rate * n.value; break; }
                i = if x[n.f as usize] <= n.thr { n.left as usize } else { n.right as usize };
            }
        }
        s
    }
    pub fn probability(&self, x: &[f64]) -> f64 { sigmoid(self.platt_a * self.raw(x) + self.platt_b) }
}

fn sigmoid(z: f64) -> f64 { 1.0 / (1.0 + (-z).exp()) }

pub fn shipped() -> Model {
    serde_json::from_str(include_str!("../models/ranker.json")).expect("models/ranker.json")
}

// ---------- candidates and features ----------
fn digits(s: &str) -> String { s.chars().filter(|c| c.is_ascii_digit()).collect() }

fn ref_in(narr_digits: &str, narr_upper: &str, id: &str) -> bool {
    let up = id.to_ascii_uppercase();
    if narr_upper.contains(&up) { return true; }
    let d = digits(id);
    d.len() >= 4 && narr_digits.contains(&d)
}

fn transposed_in(narr_digits: &str, id: &str) -> bool {
    let d: Vec<char> = digits(id).chars().collect();
    if d.len() < 4 { return false; }
    for i in 0..d.len() - 1 {
        if d[i] == d[i + 1] { continue; }
        let mut t = d.clone();
        t.swap(i, i + 1);
        let s: String = t.into_iter().collect();
        if narr_digits.contains(&s) { return true; }
    }
    false
}

fn days(a: &str, b: &str) -> f64 {
    let p = |s: &str| chrono::NaiveDate::parse_from_str(s, "%Y-%m-%d").ok();
    match (p(a), p(b)) { (Some(x), Some(y)) => (x - y).num_days() as f64, _ => 0.0 }
}

pub struct Cand { pub idx: Vec<usize>, pub total: i64, pub kind: &'static str, pub x: Vec<f64> }

/// Candidate sets near the amount, with their features.
pub fn candidates(amount: i64, narrative: &str, items: &[OpenItem], as_of: &str) -> Vec<Cand> {
    let narr_upper = narrative.to_ascii_uppercase();
    let narr_digits = digits(narrative);
    // keep the 14 items closest to the amount (and all referenced ones)
    let mut order: Vec<usize> = (0..items.len()).collect();
    order.sort_by_key(|&i| (items[i].open_cents - amount).abs());
    let mut pool: Vec<usize> = order.iter().copied().take(14).collect();
    for i in 0..items.len() { if !pool.contains(&i) && ref_in(&narr_digits, &narr_upper, &items[i].invoice_id) { pool.push(i); } }
    let tol = (amount as f64 * 0.12) as i64;
    let mut sets: Vec<Vec<usize>> = Vec::new();
    let n = pool.len();
    for a in 0..n {
        sets.push(vec![pool[a]]);
        for b in a + 1..n {
            sets.push(vec![pool[a], pool[b]]);
            for c in b + 1..n { sets.push(vec![pool[a], pool[b], pool[c]]); }
        }
    }
    let referenced: Vec<bool> = items.iter().map(|o| ref_in(&narr_digits, &narr_upper, &o.invoice_id)).collect();
    let mut oldest: Vec<usize> = (0..items.len()).collect();
    oldest.sort_by(|&x, &y| items[x].due_date.cmp(&items[y].due_date));
    let mut out: Vec<Cand> = sets.into_iter().filter_map(|s| {
        let total: i64 = s.iter().map(|&i| items[i].open_cents).sum();
        let gap = total - amount;
        if gap.abs() > tol { return None; }
        let taxable: i64 = s.iter().map(|&i| items[i].taxable_cents.unwrap_or(items[i].open_cents)).sum();
        let tds = [0.01, 0.02, 0.05, 0.10].iter().any(|r| (total - (taxable as f64 * r).round() as i64 - amount).abs() <= 1);
        let charges = gap > 0 && gap <= 2500;
        let kind = if gap == 0 { "exact" } else if tds { "tds" } else if charges { "bank_charges" } else if gap > 0 { "short" } else { "over" };
        let refs = s.iter().filter(|&&i| referenced[i]).count() as f64;
        let other_ref = (0..items.len()).any(|i| referenced[i] && !s.contains(&i));
        let overdue: f64 = s.iter().map(|&i| days(as_of, items[i].due_date.as_deref().unwrap_or(as_of))).sum::<f64>() / s.len() as f64 / 30.0;
        let k = s.len();
        let oldest_first = { let mut a = s.clone(); a.sort(); let mut b: Vec<usize> = oldest.iter().copied().take(k).collect(); b.sort(); a == b };
        let transposed = s.iter().any(|&i| !referenced[i] && transposed_in(&narr_digits, &items[i].invoice_id));
        let rel = gap as f64 / amount.max(1) as f64;
        let bucket = if gap == 0 { 0.0 } else if gap.abs() <= 2500 { 1.0 } else if rel.abs() <= 0.02 { 2.0 } else if rel.abs() <= 0.10 { 3.0 } else { 4.0 };
        Some(Cand { idx: s, total, kind, x: vec![rel, (gap == 0) as i32 as f64, tds as i32 as f64, charges as i32 as f64, refs / k as f64,
            other_ref as i32 as f64, k as f64, overdue, oldest_first as i32 as f64, transposed as i32 as f64, items.len() as f64 / 10.0, 0.0, bucket] })
    }).collect();
    // ambiguity: how many other candidates have the same total
    let totals: Vec<i64> = out.iter().map(|c| c.total).collect();
    for c in out.iter_mut() { c.x[11] = (totals.iter().filter(|&&t| t == c.total).count() - 1) as f64; }
    out
}

pub fn rank(model: &Model, req: &RankRequest) -> RankResult {
    let as_of = req.as_of.clone().unwrap_or_else(|| req.open_items.iter().filter_map(|o| o.due_date.clone()).max().unwrap_or_default());
    let mut cs: Vec<(f64, Cand)> = candidates(req.amount_cents, &req.narrative, &req.open_items, &as_of).into_iter()
        .map(|c| (model.probability(&c.x), c)).collect();
    cs.sort_by(|a, b| b.0.partial_cmp(&a.0).unwrap());
    RankResult {
        candidates: cs.into_iter().take(req.top.unwrap_or(5)).map(|(p, c)| RankedCandidate {
            invoice_ids: c.idx.iter().map(|&i| req.open_items[i].invoice_id.clone()).collect(),
            total_cents: c.total, gap_cents: c.total - req.amount_cents, kind: c.kind.into(), probability: (p * 10000.0).round() / 10000.0,
        }).collect(),
        model_version: model.version.clone(),
        proposal_threshold: model.proposal_threshold,
    }
}

// ---------- training ----------
struct Rng(u64);
impl Rng {
    fn next(&mut self) -> u64 { self.0 = self.0.wrapping_add(0x9E3779B97F4A7C15); let mut z = self.0; z = (z ^ (z >> 30)).wrapping_mul(0xBF58476D1CE4E5B9); z = (z ^ (z >> 27)).wrapping_mul(0x94D049BB133111EB); z ^ (z >> 31) }
    fn f(&mut self) -> f64 { (self.next() >> 11) as f64 / (1u64 << 53) as f64 }
    fn range(&mut self, n: usize) -> usize { (self.next() % n as u64) as usize }
}

/// One synthetic payment: the customer's open items, the narration, the amount and the set actually paid.
pub struct Example { pub items: Vec<OpenItem>, pub narrative: String, pub amount: i64, pub truth: Vec<usize>, pub as_of: String }

pub fn synth(n: usize, seed: u64) -> Vec<Example> {
    let mut r = Rng(seed);
    let base = chrono::NaiveDate::from_ymd_opt(2026, 12, 15).unwrap();
    (0..n).map(|_| {
        let k = 3 + r.range(13);
        let mut items: Vec<OpenItem> = (0..k).map(|j| {
            let amt = ((r.f() * 4.0 + 1.0).exp() * 2000.0).round() as i64 * 100 + r.range(100) as i64;
            let due = base - chrono::Duration::days(r.range(120) as i64) + chrono::Duration::days(15);
            OpenItem { invoice_id: format!("INV-{}", 10000 + r.range(89999) + j), open_cents: amt, taxable_cents: Some((amt as f64 / 1.18).round() as i64),
                due_date: Some(due.format("%Y-%m-%d").to_string()) }
        }).collect();
        // hard cases: a twin amount, and sets that add up like the real one
        if r.f() < 0.3 && k >= 4 { let a = items[0].open_cents; items[1].open_cents = a; }
        if r.f() < 0.2 && k >= 5 { items[4].open_cents = items[2].open_cents + items[3].open_cents; }
        let mut by_due: Vec<usize> = (0..k).collect();
        by_due.sort_by(|&a, &b| items[a].due_date.cmp(&items[b].due_date));
        let m = 1 + r.range(3).min(k - 1);
        let truth: Vec<usize> = if r.f() < 0.7 { by_due.iter().copied().take(m).collect() } else {
            let mut t = Vec::new(); while t.len() < m { let i = r.range(k); if !t.contains(&i) { t.push(i); } } t };
        let total: i64 = truth.iter().map(|&i| items[i].open_cents).sum();
        let taxable: i64 = truth.iter().map(|&i| items[i].taxable_cents.unwrap()).sum();
        let roll = r.f();
        let amount = if roll < 0.6 { total } else if roll < 0.75 { total - (taxable as f64 * [0.02, 0.10][r.range(2)]).round() as i64 }
            else if roll < 0.85 { total - (100 + r.range(2400)) as i64 } else if roll < 0.92 { total - (total as f64 * r.f() * 0.06) as i64 - 1 }
            else { total + (total as f64 * r.f() * 0.03) as i64 + 1 }; // an overpayment: the extra stays on account
        let mut narrative = format!("NEFT-UTR{}-CUSTOMER", 100000 + r.range(899999));
        for &i in &truth {
            let p = r.f();
            if p < 0.45 { narrative.push_str(&format!(" {}", items[i].invoice_id)); }
            else if p < 0.55 { let mut d: Vec<char> = digits(&items[i].invoice_id).chars().collect(); let j = r.range(d.len() - 1); d.swap(j, j + 1); narrative.push_str(&format!(" INV{}", d.into_iter().collect::<String>())); }
        }
        if r.f() < 0.05 { let i = r.range(k); narrative.push_str(&format!(" {}", items[i].invoice_id)); } // a wrong or extra reference
        Example { items, narrative, amount: amount.max(100), truth: { let mut t = truth; t.sort(); t }, as_of: base.format("%Y-%m-%d").to_string() }
    }).collect()
}

fn rows(ex: &[Example]) -> (Vec<Vec<f64>>, Vec<f64>, Vec<usize>) {
    let (mut xs, mut ys, mut group) = (Vec::new(), Vec::new(), Vec::new());
    for (g, e) in ex.iter().enumerate() {
        for c in candidates(e.amount, &e.narrative, &e.items, &e.as_of) {
            let mut s = c.idx.clone(); s.sort();
            ys.push((s == e.truth) as i32 as f64); xs.push(c.x); group.push(g);
        }
    }
    (xs, ys, group)
}

fn fit_tree(bins: &[Vec<u8>], edges: &[Vec<f64>], grad: &[f64], hess: &[f64], rows: Vec<usize>, depth: usize, nodes: &mut Vec<Node>) -> u32 {
    let g: f64 = rows.iter().map(|&i| grad[i]).sum();
    let h: f64 = rows.iter().map(|&i| hess[i]).sum();
    let lambda = 1.0;
    let me = nodes.len() as u32;
    nodes.push(Node { f: -1, thr: 0.0, left: 0, right: 0, value: -g / (h + lambda) });
    if depth == 0 || rows.len() < 40 { return me; }
    let mut best = (0.0f64, usize::MAX, 0usize);
    for f in 0..FEATURES.len() {
        let nb = edges[f].len() + 1;
        let (mut gb, mut hb) = (vec![0.0; nb], vec![0.0; nb]);
        for &i in &rows { let b = bins[i][f] as usize; gb[b] += grad[i]; hb[b] += hess[i]; }
        let (mut gl, mut hl) = (0.0, 0.0);
        for b in 0..nb - 1 {
            gl += gb[b]; hl += hb[b];
            let (gr, hr) = (g - gl, h - hl);
            if hl < 1.0 || hr < 1.0 { continue; }
            let gain = gl * gl / (hl + lambda) + gr * gr / (hr + lambda) - g * g / (h + lambda);
            if gain > best.0 { best = (gain, f, b); }
        }
    }
    if best.1 == usize::MAX || best.0 < 1e-6 { return me; }
    let (f, b) = (best.1, best.2);
    let (l, r): (Vec<usize>, Vec<usize>) = rows.into_iter().partition(|&i| (bins[i][f] as usize) <= b);
    let left = fit_tree(bins, edges, grad, hess, l, depth - 1, nodes);
    let right = fit_tree(bins, edges, grad, hess, r, depth - 1, nodes);
    nodes[me as usize] = Node { f: f as i32, thr: edges[f][b], left, right, value: 0.0 };
    me
}

/// Top-1 accuracy, and accuracy and coverage of proposals at or above `threshold`.
fn evaluate(model: &Model, ex: &[Example], threshold: f64) -> (f64, f64, f64, usize) {
    let (mut top1, mut proposed, mut proposed_right) = (0usize, 0usize, 0usize);
    for e in ex {
        let cs = candidates(e.amount, &e.narrative, &e.items, &e.as_of);
        let best = cs.iter().map(|c| (model.probability(&c.x), c)).max_by(|a, b| a.0.partial_cmp(&b.0).unwrap());
        if let Some((p, c)) = best {
            let mut s = c.idx.clone(); s.sort();
            let right = s == e.truth;
            if right { top1 += 1; }
            if p >= threshold { proposed += 1; if right { proposed_right += 1; } }
        }
    }
    let n = ex.len().max(1) as f64;
    (top1 as f64 / n, proposed_right as f64 / proposed.max(1) as f64, proposed as f64 / n, proposed)
}

pub fn train(n: usize, seed: u64, rounds: usize) -> Model {
    let all = synth(n, seed);
    let (n_train, n_cal) = (n * 6 / 10, n * 2 / 10);
    let (train_ex, rest) = all.split_at(n_train);
    let (cal_ex, test_ex) = rest.split_at(n_cal);
    let (xs, ys, _) = rows(train_ex);
    // 32 quantile bins per feature
    let edges: Vec<Vec<f64>> = (0..FEATURES.len()).map(|f| {
        let mut v: Vec<f64> = xs.iter().map(|x| x[f]).collect();
        v.sort_by(|a, b| a.partial_cmp(b).unwrap());
        let mut e: Vec<f64> = (1..32).map(|q| v[(q * (v.len() - 1)) / 32]).collect();
        e.dedup();
        e
    }).collect();
    let bins: Vec<Vec<u8>> = xs.iter().map(|x| (0..FEATURES.len()).map(|f| edges[f].partition_point(|&e| e < x[f]) as u8).collect()).collect();
    let pos = ys.iter().sum::<f64>() / ys.len() as f64;
    let base = (pos / (1.0 - pos)).ln();
    let lr = 0.15;
    let mut score = vec![base; ys.len()];
    let mut trees = Vec::new();
    for _ in 0..rounds {
        let p: Vec<f64> = score.iter().map(|&s| sigmoid(s)).collect();
        let grad: Vec<f64> = p.iter().zip(&ys).map(|(p, y)| p - y).collect();
        let hess: Vec<f64> = p.iter().map(|p| (p * (1.0 - p)).max(1e-6)).collect();
        let mut nodes = Vec::new();
        fit_tree(&bins, &edges, &grad, &hess, (0..ys.len()).collect(), 3, &mut nodes);
        for (i, x) in xs.iter().enumerate() {
            let mut j = 0usize;
            loop { let nd = &nodes[j]; if nd.f < 0 { score[i] += lr * nd.value; break; } j = if x[nd.f as usize] <= nd.thr { nd.left as usize } else { nd.right as usize }; }
        }
        trees.push(nodes);
    }
    let mut model = Model { version: String::new(), features: FEATURES.iter().map(|s| s.to_string()).collect(), base, learning_rate: lr, trees,
        platt_a: 1.0, platt_b: 0.0, proposal_threshold: 0.9, metrics: serde_json::Value::Null };
    // Platt calibration on the calibration fold
    let (cx, cy, _) = rows(cal_ex);
    let raw: Vec<f64> = cx.iter().map(|x| model.raw(x)).collect();
    let (mut a, mut b) = (1.0f64, 0.0f64);
    for _ in 0..2000 {
        let (mut ga, mut gb) = (0.0, 0.0);
        for (s, y) in raw.iter().zip(&cy) { let p = sigmoid(a * s + b); ga += (p - y) * s; gb += p - y; }
        a -= 0.5 * ga / raw.len() as f64; b -= 0.5 * gb / raw.len() as f64;
    }
    model.platt_a = a; model.platt_b = b;
    // the proposal threshold: the lowest probability whose proposals are at least 98.5% right on the calibration fold
    let mut threshold = 0.99;
    for t in [0.8, 0.85, 0.9, 0.95, 0.97, 0.99] {
        let (_, acc, _, n) = evaluate(&model, cal_ex, t);
        if n > 0 && acc >= 0.985 { threshold = t; break; }
    }
    model.proposal_threshold = threshold;
    let (top1, acc, cov, n_prop) = evaluate(&model, test_ex, threshold);
    model.metrics = serde_json::json!({
        "examples": { "train": train_ex.len(), "calibration": cal_ex.len(), "test": test_ex.len() },
        "candidate_rows_train": ys.len(), "rounds": rounds, "seed": seed,
        "test_top1_accuracy": (top1 * 10000.0).round() / 10000.0,
        "test_proposal_accuracy": (acc * 10000.0).round() / 10000.0,
        "test_proposal_coverage": (cov * 10000.0).round() / 10000.0,
        "test_proposals": n_prop,
        "target_proposal_accuracy": 0.985,
        "data": "synthetic payments with twin amounts, look-alike sums, partial and transposed references, TDS, bank charges, short pays and overpayments"
    });
    model.version = format!("ranker-gbdt-{}r-seed{}", rounds, seed);
    model
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn shipped_model_scores_the_paid_set_first() {
        let m = shipped();
        let items = vec![
            OpenItem { invoice_id: "INV-20001".into(), open_cents: 500000, taxable_cents: None, due_date: Some("2026-11-01".into()) },
            OpenItem { invoice_id: "INV-20002".into(), open_cents: 250000, taxable_cents: None, due_date: Some("2026-11-15".into()) },
            OpenItem { invoice_id: "INV-20003".into(), open_cents: 250000, taxable_cents: None, due_date: Some("2026-12-01".into()) },
        ];
        let r = rank(&m, &RankRequest { amount_cents: 250000, narrative: "NEFT payment INV-20003".into(), open_items: items, as_of: Some("2026-12-15".into()), top: None });
        assert_eq!(r.candidates[0].invoice_ids, vec!["INV-20003".to_string()]);
        assert!(r.candidates[0].probability > r.candidates[1].probability);
    }
    #[test]
    fn shipped_model_meets_its_target_on_fresh_data() {
        let m = shipped();
        let fresh = synth(1500, 999);
        let (_, acc, cov, n) = evaluate(&m, &fresh, m.proposal_threshold);
        assert!(n > 300, "too few proposals: {n}");
        assert!(acc >= 0.98, "proposal accuracy {acc} (coverage {cov})");
    }
}
