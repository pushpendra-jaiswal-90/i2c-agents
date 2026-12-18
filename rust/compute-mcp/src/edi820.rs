//! Minimal EDI 820 (payment order / remittance advice) parser.
//! Segments end with '~', elements split on '*'. Supported: BPR, TRN, N1, RMR, ADX.
use crate::money::parse_decimal_cents;
use schemars::JsonSchema;
use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema, PartialEq)]
pub struct Adjustment {
    /// Positive cents the customer deducted.
    pub amount_cents: i64,
    /// Retailer reason code, e.g. PROMO, SHORT, PRICE.
    pub reason_code: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema, PartialEq)]
pub struct RemittanceLine {
    /// Invoice number exactly as the customer wrote it (may contain typos).
    pub invoice_ref: String,
    pub paid_cents: i64,
    pub invoice_amount_cents: i64,
    pub adjustments: Vec<Adjustment>,
}

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema, PartialEq)]
pub struct Remittance {
    pub trace_ref: String,
    pub payer_id: String,
    pub total_cents: i64,
    pub lines: Vec<RemittanceLine>,
}

pub fn parse(content: &str) -> Result<Remittance, String> {
    let mut rem = Remittance { trace_ref: String::new(), payer_id: String::new(), total_cents: 0, lines: vec![] };
    for seg in content.split('~') {
        let seg = seg.trim();
        if seg.is_empty() {
            continue;
        }
        let e: Vec<&str> = seg.split('*').collect();
        let get = |i: usize| e.get(i).copied().unwrap_or("");
        match e[0] {
            "BPR" => rem.total_cents = parse_decimal_cents(get(2))?,
            "TRN" => rem.trace_ref = get(2).to_string(),
            "N1" if get(1) == "PR" => rem.payer_id = get(4).to_string(),
            "RMR" => rem.lines.push(RemittanceLine {
                invoice_ref: get(2).to_string(),
                paid_cents: parse_decimal_cents(get(4))?,
                invoice_amount_cents: parse_decimal_cents(get(5))?,
                adjustments: vec![],
            }),
            "ADX" => {
                let line = rem.lines.last_mut().ok_or("ADX before any RMR")?;
                // ADX amounts are negative in the file; store the deduction as positive cents.
                line.adjustments.push(Adjustment {
                    amount_cents: parse_decimal_cents(get(1))?.abs(),
                    reason_code: get(2).to_string(),
                });
            }
            _ => {}
        }
    }
    if rem.trace_ref.is_empty() {
        return Err("missing TRN segment".into());
    }
    let sum: i64 = rem.lines.iter().map(|l| l.paid_cents).sum();
    if !rem.lines.is_empty() && sum != rem.total_cents {
        return Err(format!("RMR paid amounts sum to {sum} but BPR total is {}", rem.total_cents));
    }
    Ok(rem)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn parses_short_pay() {
        let f = "ST*820*0001~BPR*C*450.00*C*ACH~TRN*1*BREF0002~N1*PR*Retailer*91*CUST-02~ENT*1~RMR*IV*INV-1001*PI*450.00*500.00~ADX*-50.00*PROMO~SE*7*0001~";
        let r = parse(f).unwrap();
        assert_eq!(r.trace_ref, "BREF0002");
        assert_eq!(r.payer_id, "CUST-02");
        assert_eq!(r.lines[0].adjustments[0].amount_cents, 5000);
    }
    #[test]
    fn rejects_totals_that_do_not_tie() {
        let f = "BPR*C*400.00~TRN*1*X~RMR*IV*INV-1*PI*450.00*500.00~";
        assert!(parse(f).is_err());
    }
}
