//! Pull the payment rail, UTR, VPA and virtual account out of Indian bank narrations.
//! Banks write these differently; the patterns below cover the common shapes, for example:
//!   NEFT-HDFCN52026121512345678-ACME TRADERS-INV 1001
//!   NEFT/N349261234567890/ACME TRADERS
//!   RTGS/UTIBR52026121500012345/ACME TRADERS
//!   IMPS/P2A/634912345678/ACME/HDFC
//!   UPI/634912345678/acme@okhdfcbank/Payment for INV-1001
//!   BY TRANSFER-VA AXISVA0012345 ...
use crate::txn::BankTxn;

fn is_utr_like(s: &str) -> bool {
    let s = s.trim();
    // NEFT: 16 chars (4-letter bank + 'N' + ...) ; RTGS: 22 chars ; IMPS/UPI RRN: 12 digits
    (s.len() == 12 && s.chars().all(|c| c.is_ascii_digit()))
        || ((16..=22).contains(&s.len()) && s.chars().all(|c| c.is_ascii_alphanumeric()) && s.chars().take(4).all(|c| c.is_ascii_alphabetic()))
}

pub fn is_vpa(s: &str) -> bool {
    match s.split_once('@') {
        Some((h, p)) => !h.is_empty() && h.len() <= 256 && !p.is_empty()
            && h.chars().all(|c| c.is_ascii_alphanumeric() || ".-_".contains(c))
            && p.chars().all(|c| c.is_ascii_alphanumeric()),
        None => false,
    }
}

/// Fill rail / utr / vpa / virtual_account / counterparty_name from `t.narrative` where empty.
pub fn enrich(t: &mut BankTxn) {
    let n = t.narrative.trim().to_string();
    let upper = n.to_ascii_uppercase();
    let parts: Vec<&str> = n.split(['/', '-', ':', ' ']).map(str::trim).filter(|p| !p.is_empty()).collect();
    let first = parts.first().map(|s| s.to_ascii_uppercase()).unwrap_or_default();
    let rail = match first.as_str() {
        "NEFT" | "RTGS" | "IMPS" | "UPI" | "NACH" | "ACH" => Some(first.clone()),
        "CHQ" | "CHEQUE" | "CLG" => Some("CHEQUE".to_string()),
        _ if upper.contains("UPI") => Some("UPI".into()),
        _ if upper.contains("NEFT") => Some("NEFT".into()),
        _ if upper.contains("RTGS") => Some("RTGS".into()),
        _ if upper.contains("IMPS") => Some("IMPS".into()),
        _ => None,
    };
    if t.rail.is_empty() || t.rail == "OTHER" {
        if let Some(r) = rail.clone() { t.rail = r; }
    }
    if t.utr.is_none() {
        t.utr = parts.iter().skip(1).find(|p| is_utr_like(p)).map(|s| s.to_string());
    }
    if t.vpa.is_none() {
        t.vpa = n.split(['/', ' ', '-']).find(|p| is_vpa(p)).map(|s| s.to_ascii_lowercase());
    }
    if t.virtual_account.is_none() {
        // "VA <id>" or a token that starts with a known VA prefix pattern: letters + digits, flagged by "VA"
        let toks: Vec<&str> = n.split(|c: char| c.is_whitespace() || c == '/' || c == '-').filter(|s| !s.is_empty()).collect();
        for w in toks.windows(2) {
            if w[0].eq_ignore_ascii_case("VA") || w[0].eq_ignore_ascii_case("VAN") {
                t.virtual_account = Some(w[1].to_string());
            }
        }
    }
    if t.counterparty_name.is_none() {
        // The first alphabetic segment after the reference is usually the remitter name.
        let segs: Vec<&str> = n.split(['/', '-']).map(str::trim).collect();
        if rail.is_some() {
            if let Some(i) = segs.iter().position(|p| is_utr_like(p)) {
                if let Some(name) = segs.iter().skip(i + 1).find(|s| {
                    !s.is_empty() && s.chars().any(|c| c.is_ascii_alphabetic()) && !is_vpa(s) && !matches!(s.to_ascii_uppercase().as_str(), "P2A" | "P2M")
                }) {
                    t.counterparty_name = Some(name.to_string());
                }
            }
        }
    }
    if t.bank_ref.is_empty() {
        if let Some(u) = &t.utr { t.bank_ref = u.clone(); }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn run(n: &str) -> BankTxn {
        let mut t = BankTxn { narrative: n.into(), ..Default::default() };
        enrich(&mut t);
        t
    }
    #[test]
    fn neft() {
        let t = run("NEFT-HDFCN52026121512345678-ACME TRADERS-INV 1001");
        assert_eq!(t.rail, "NEFT");
        assert_eq!(t.utr.as_deref(), Some("HDFCN52026121512345678"));
        assert_eq!(t.counterparty_name.as_deref(), Some("ACME TRADERS"));
    }
    #[test]
    fn rtgs() {
        let t = run("RTGS/UTIBR52026121500012345/ACME TRADERS");
        assert_eq!(t.rail, "RTGS");
        assert_eq!(t.utr.as_deref(), Some("UTIBR52026121500012345"));
    }
    #[test]
    fn upi() {
        let t = run("UPI/634912345678/acme@okhdfcbank/Payment for INV-1001");
        assert_eq!(t.rail, "UPI");
        assert_eq!(t.utr.as_deref(), Some("634912345678"));
        assert_eq!(t.vpa.as_deref(), Some("acme@okhdfcbank"));
    }
    #[test]
    fn imps_and_va() {
        let t = run("IMPS/P2A/634912345679/ACME/HDFC VA I2CVA0001");
        assert_eq!(t.rail, "IMPS");
        assert_eq!(t.utr.as_deref(), Some("634912345679"));
        assert_eq!(t.virtual_account.as_deref(), Some("I2CVA0001"));
    }
}
