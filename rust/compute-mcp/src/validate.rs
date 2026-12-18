//! Bank identifier checks: IFSC, IBAN (mod 97), BIC, UPI VPA, Indian account numbers.
use schemars::JsonSchema;
use serde::{Deserialize, Serialize};

#[derive(Debug, Serialize, Deserialize, JsonSchema)]
pub struct Validation {
    pub kind: String,
    pub value: String,
    pub valid: bool,
    pub reason: Option<String>,
    /// IFSC: bank code (first 4). BIC: bank code + country. IBAN: country.
    pub bank: Option<String>,
    pub country: Option<String>,
}

fn v(kind: &str, value: &str, valid: bool, reason: Option<&str>, bank: Option<String>, country: Option<String>) -> Validation {
    Validation { kind: kind.into(), value: value.into(), valid, reason: reason.map(Into::into), bank, country }
}

pub fn ifsc(s: &str) -> Validation {
    let s = s.trim().to_ascii_uppercase();
    let b = s.as_bytes();
    let ok = b.len() == 11 && b[..4].iter().all(u8::is_ascii_alphabetic) && b[4] == b'0' && b[5..].iter().all(u8::is_ascii_alphanumeric);
    v("ifsc", &s, ok, (!ok).then_some("IFSC is 4 letters, a zero, then 6 letters or digits"), ok.then(|| s[..4].to_string()), Some("IN".into()))
}

pub fn bic(s: &str) -> Validation {
    let s = s.trim().to_ascii_uppercase();
    let b = s.as_bytes();
    let ok = (b.len() == 8 || b.len() == 11) && b[..6].iter().all(u8::is_ascii_alphabetic) && b[6..].iter().all(u8::is_ascii_alphanumeric);
    v("bic", &s, ok, (!ok).then_some("BIC is 8 or 11 characters: bank(4) country(2) location(2) branch(3)"),
      ok.then(|| s[..4].to_string()), ok.then(|| s[4..6].to_string()))
}

pub fn iban(s: &str) -> Validation {
    let s: String = s.chars().filter(|c| !c.is_whitespace()).collect::<String>().to_ascii_uppercase();
    if s.len() < 15 || s.len() > 34 || !s.chars().all(|c| c.is_ascii_alphanumeric()) || !s[..2].chars().all(|c| c.is_ascii_alphabetic()) {
        return v("iban", &s, false, Some("IBAN is 15 to 34 letters and digits starting with a country code"), None, None);
    }
    let r = format!("{}{}", &s[4..], &s[..4]);
    let mut rem: u32 = 0;
    for c in r.chars() {
        let d = if c.is_ascii_digit() { c as u32 - '0' as u32 } else { c as u32 - 'A' as u32 + 10 };
        rem = if d >= 10 { (rem * 100 + d) % 97 } else { (rem * 10 + d) % 97 };
    }
    let ok = rem == 1;
    v("iban", &s, ok, (!ok).then_some("IBAN check digits do not verify (mod 97)"), None, Some(s[..2].to_string()))
}

pub fn vpa(s: &str) -> Validation {
    let s = s.trim().to_ascii_lowercase();
    let ok = crate::narration::is_vpa(&s);
    v("vpa", &s, ok, (!ok).then_some("UPI VPA is handle@psp"), ok.then(|| s.split('@').nth(1).unwrap().to_string()), Some("IN".into()))
}

pub fn indian_account(s: &str) -> Validation {
    let s = s.trim().to_string();
    let ok = (9..=18).contains(&s.len()) && s.chars().all(|c| c.is_ascii_digit());
    v("account_in", &s, ok, (!ok).then_some("Indian account numbers are 9 to 18 digits"), None, Some("IN".into()))
}

pub fn check(kind: &str, value: &str) -> Result<Validation, String> {
    Ok(match kind {
        "ifsc" => ifsc(value),
        "bic" => bic(value),
        "iban" => iban(value),
        "vpa" => vpa(value),
        "account_in" => indian_account(value),
        other => return Err(format!("unknown_kind: {other} (use ifsc, bic, iban, vpa, account_in)")),
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn identifiers() {
        assert!(ifsc("HDFC0001234").valid);
        assert!(!ifsc("HDFC1001234").valid);
        assert!(bic("HDFCINBBXXX").valid);
        assert!(bic("DEUTDEFF").valid);
        assert!(iban("GB82 WEST 1234 5698 7654 32").valid);
        assert!(!iban("GB82 WEST 1234 5698 7654 33").valid);
        assert!(vpa("acme@okhdfcbank").valid);
        assert!(!vpa("acme").valid);
        assert!(indian_account("50100123456789").valid);
    }
}
