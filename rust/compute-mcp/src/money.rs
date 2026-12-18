//! Money is always integer minor units (cents, paise, fils). Never floats.
//! Field names say `_cents` for historical reasons; read them as "minor units of `currency`".

/// ISO 4217 minor-unit exponent. Defaults to 2.
pub fn exponent(currency: &str) -> u32 {
    match currency.to_ascii_uppercase().as_str() {
        "JPY" | "KRW" | "VND" | "CLP" | "ISK" | "UGX" | "XOF" | "XAF" => 0,
        "BHD" | "KWD" | "OMR" | "JOD" | "TND" | "LYD" | "IQD" => 3,
        _ => 2,
    }
}

/// Parse "487310.42", "-2000", "12.5" into cents. Rejects more than 2 decimals.
pub fn parse_decimal_cents(s: &str) -> Result<i64, String> {
    parse_minor(s, 2)
}

/// Parse a decimal amount into minor units with `exp` decimals.
/// Accepts '.' or ',' as the decimal mark (SWIFT MT uses ','), and strips thousands
/// separators in Indian ("1,23,456.78") or Western ("123,456.78") grouping when a '.' is present.
pub fn parse_minor(s: &str, exp: u32) -> Result<i64, String> {
    let s = s.trim();
    if s.is_empty() {
        return Err("empty amount".into());
    }
    let (neg, body) = match s.strip_prefix('-') {
        Some(rest) => (true, rest.trim()),
        None => (false, s.strip_prefix('+').unwrap_or(s)),
    };
    let body: String = if body.contains('.') {
        body.replace(',', "")
    } else if body.matches(',').count() == 1 {
        // SWIFT style "1234,56" (decimal comma) when the part after it is short
        let (_, f) = body.split_once(',').unwrap();
        if f.len() <= exp as usize { body.replace(',', ".") } else { body.replace(',', "") }
    } else {
        body.replace(',', "")
    };
    let (whole, frac) = match body.split_once('.') {
        Some((w, f)) => (if w.is_empty() { "0" } else { w }, f),
        None => (body.as_str(), ""),
    };
    if whole.is_empty() || !whole.chars().all(|c| c.is_ascii_digit()) {
        return Err(format!("bad amount: {s}"));
    }
    if frac.len() > exp as usize || !frac.chars().all(|c| c.is_ascii_digit()) {
        return Err(format!("bad amount: {s}"));
    }
    let whole: i64 = whole.parse().map_err(|_| format!("bad amount: {s}"))?;
    let mut frac_minor: i64 = if frac.is_empty() { 0 } else { frac.parse().map_err(|_| format!("bad amount: {s}"))? };
    for _ in frac.len()..exp as usize {
        frac_minor *= 10;
    }
    let v = whole
        .checked_mul(10_i64.pow(exp))
        .and_then(|w| w.checked_add(frac_minor))
        .ok_or_else(|| format!("amount overflow: {s}"))?;
    Ok(if neg { -v } else { v })
}

/// Format minor units as a plain decimal string ("1234.50"), for files that banks read.
pub fn format_minor(v: i64, exp: u32) -> String {
    let sign = if v < 0 { "-" } else { "" };
    let a = v.unsigned_abs();
    if exp == 0 {
        return format!("{sign}{a}");
    }
    let d = 10_u64.pow(exp);
    format!("{sign}{}.{:0width$}", a / d, a % d, width = exp as usize)
}

/// Western thousands grouping for display: 1234567.89 -> "1,234,567.89". Never use in bank files.
pub fn format_grouped(v: i64, exp: u32) -> String {
    let s = format_minor(v, exp);
    let (sign, s) = s.strip_prefix('-').map(|r| ("-", r)).unwrap_or(("", s.as_str()));
    let (w, f) = s.split_once('.').map(|(w, f)| (w, Some(f))).unwrap_or((s, None));
    let mut out = String::new();
    for (i, ch) in w.chars().enumerate() {
        if i > 0 && (w.len() - i) % 3 == 0 { out.push(','); }
        out.push(ch);
    }
    match f { Some(f) => format!("{sign}{out}.{f}"), None => format!("{sign}{out}") }
}

/// Indian digit grouping for display: 12345678.90 -> "1,23,45,678.90".
pub fn format_inr(v: i64) -> String {
    let s = format_minor(v, 2);
    let (sign, s) = s.strip_prefix('-').map(|r| ("-", r)).unwrap_or(("", s.as_str()));
    let (w, f) = s.split_once('.').unwrap();
    let mut out = String::new();
    let n = w.len();
    for (i, c) in w.chars().enumerate() {
        out.push(c);
        let left = n - i - 1;
        if left > 0 && (left == 3 || (left > 3 && (left - 3) % 2 == 0)) {
            out.push(',');
        }
    }
    format!("{sign}{out}.{f}")
}

/// Rupees in words, Indian system (crore, lakh), e.g. for invoices.
pub fn inr_in_words(paise: i64) -> String {
    fn below_100(n: u64) -> String {
        const ONES: [&str; 20] = ["", "One", "Two", "Three", "Four", "Five", "Six", "Seven", "Eight", "Nine", "Ten",
            "Eleven", "Twelve", "Thirteen", "Fourteen", "Fifteen", "Sixteen", "Seventeen", "Eighteen", "Nineteen"];
        const TENS: [&str; 10] = ["", "", "Twenty", "Thirty", "Forty", "Fifty", "Sixty", "Seventy", "Eighty", "Ninety"];
        if n < 20 { ONES[n as usize].to_string() } else {
            let t = TENS[(n / 10) as usize];
            if n % 10 == 0 { t.to_string() } else { format!("{t} {}", ONES[(n % 10) as usize]) }
        }
    }
    fn below_1000(n: u64) -> String {
        let h = n / 100;
        let r = n % 100;
        match (h, r) {
            (0, r) => below_100(r),
            (h, 0) => format!("{} Hundred", below_100(h)),
            (h, r) => format!("{} Hundred {}", below_100(h), below_100(r)),
        }
    }
    fn words(mut n: u64) -> String {
        if n == 0 { return "Zero".into(); }
        let mut parts = vec![];
        let crore = n / 10_000_000; n %= 10_000_000;
        let lakh = n / 100_000; n %= 100_000;
        let thousand = n / 1000; n %= 1000;
        if crore > 0 { parts.push(format!("{} Crore", words(crore))); }
        if lakh > 0 { parts.push(format!("{} Lakh", below_100(lakh))); }
        if thousand > 0 { parts.push(format!("{} Thousand", below_100(thousand))); }
        if n > 0 { parts.push(below_1000(n)); }
        parts.join(" ")
    }
    let a = paise.unsigned_abs();
    let (r, p) = (a / 100, a % 100);
    let mut s = format!("Rupees {}", words(r));
    if p > 0 { s.push_str(&format!(" and {} Paise", below_100(p))); }
    s.push_str(" Only");
    s
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn parses() {
        assert_eq!(parse_decimal_cents("487310.42"), Ok(48_731_042));
        assert_eq!(parse_decimal_cents("-2000"), Ok(-200_000));
        assert_eq!(parse_decimal_cents("12.5"), Ok(1250));
        assert!(parse_decimal_cents("1.234").is_err());
        assert!(parse_decimal_cents("abc").is_err());
    }
    #[test]
    fn parses_regional_formats() {
        assert_eq!(parse_minor("1,23,456.78", 2), Ok(12_345_678));
        assert_eq!(parse_minor("1234,56", 2), Ok(123_456)); // SWIFT decimal comma
        assert_eq!(parse_minor("1,234", 2), Ok(123_400));   // thousands comma, no decimals
        assert_eq!(parse_minor("12.345", 3), Ok(12_345));   // KWD
        assert_eq!(parse_minor("500", 0), Ok(500));          // JPY
    }
    #[test]
    fn formats() {
        assert_eq!(format_minor(123_450, 2), "1234.50");
        assert_eq!(format_inr(1_234_567_890), "1,23,45,678.90");
        assert_eq!(format_inr(99_900), "999.00");
        assert_eq!(inr_in_words(1_25_43_210_50), "Rupees One Crore Twenty Five Lakh Forty Three Thousand Two Hundred Ten and Fifty Paise Only");
    }

    #[test]
    fn western_grouping() {
        assert_eq!(super::format_grouped(3_262_439, 2), "32,624.39");
        assert_eq!(super::format_grouped(-123_456_789, 2), "-1,234,567.89");
        assert_eq!(super::format_grouped(99, 2), "0.99");
        assert_eq!(super::format_grouped(1_234_567, 0), "1,234,567");
    }
}

