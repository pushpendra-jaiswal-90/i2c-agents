//! Money in the way finance teams read it (lakh and crore for INR) and plain aligned tables.

#[derive(Clone, Copy)]
pub enum Align {
    L,
    R,
}

fn symbol(cur: &str) -> String {
    match cur {
        "INR" => "₹".into(),
        "USD" => "$".into(),
        "EUR" => "€".into(),
        "GBP" => "£".into(),
        "" => String::new(),
        other => format!("{other} "),
    }
}

/// 1234567 -> "12,34,567" (Indian) or "1,234,567".
fn group(mut units: u64, indian: bool) -> String {
    let mut parts = vec![];
    let first = units % 1000;
    units /= 1000;
    if units == 0 {
        return first.to_string();
    }
    parts.push(format!("{first:03}"));
    let step = if indian { 100 } else { 1000 };
    while units > 0 {
        let p = units % step;
        units /= step;
        parts.push(if units > 0 { format!("{p:0w$}", w = if indian { 2 } else { 3 }) } else { p.to_string() });
    }
    parts.reverse();
    parts.join(",")
}

/// Full amount: ₹12,34,567.89, $1,234,567.89
pub fn money(cents: i64, cur: &str) -> String {
    let sign = if cents < 0 { "-" } else { "" };
    let c = cents.unsigned_abs();
    format!("{sign}{}{}.{:02}", symbol(cur), group(c / 100, cur == "INR"), c % 100)
}

/// Short amount: ₹3.13 Cr, ₹4.5 L, $1.75M, €250K
pub fn short_money(cents: i64, cur: &str) -> String {
    let sign = if cents < 0 { "-" } else { "" };
    let units = cents.unsigned_abs() as f64 / 100.0;
    let trim = |x: f64, d: usize| {
        let s = format!("{x:.d$}");
        if s.contains('.') { s.trim_end_matches('0').trim_end_matches('.').to_string() } else { s }
    };
    let body = if cur == "INR" {
        if units >= 1e7 { format!("{} Cr", trim(units / 1e7, 2)) } else if units >= 1e5 { format!("{} L", trim(units / 1e5, 2)) } else { group(units.round() as u64, true) }
    } else if units >= 1e9 {
        format!("{}B", trim(units / 1e9, 2))
    } else if units >= 1e6 {
        format!("{}M", trim(units / 1e6, 2))
    } else if units >= 1e4 {
        format!("{}K", trim(units / 1e3, 1))
    } else {
        group(units.round() as u64, false)
    };
    format!("{sign}{}{body}", symbol(cur))
}

const MAX_CELL: usize = 60;

fn cell(s: &str) -> String {
    let s = s.replace('\n', " ");
    if s.chars().count() > MAX_CELL { format!("{}…", s.chars().take(MAX_CELL - 1).collect::<String>()) } else { s }
}

/// Print rows under headers, columns padded to the widest cell.
pub fn table(cols: &[(&str, Align)], rows: Vec<Vec<String>>) {
    if rows.is_empty() {
        println!("(none)");
        return;
    }
    let rows: Vec<Vec<String>> = rows.into_iter().map(|r| r.iter().map(|c| cell(c)).collect()).collect();
    let mut w: Vec<usize> = cols.iter().map(|(h, _)| h.chars().count()).collect();
    for r in &rows {
        for (i, c) in r.iter().enumerate().take(w.len()) {
            w[i] = w[i].max(c.chars().count());
        }
    }
    let line = |cells: Vec<&str>| {
        let out: Vec<String> = cells.iter().enumerate().map(|(i, c)| {
            let pad = w[i].saturating_sub(c.chars().count());
            match cols[i].1 {
                Align::L => format!("{c}{}", " ".repeat(pad)),
                Align::R => format!("{}{c}", " ".repeat(pad)),
            }
        }).collect();
        println!("{}", out.join("  ").trim_end());
    };
    line(cols.iter().map(|(h, _)| *h).collect());
    for r in &rows {
        line(r.iter().map(String::as_str).collect());
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn indian_and_western_grouping() {
        assert_eq!(money(123456789, "INR"), "₹12,34,567.89");
        assert_eq!(money(123456789, "USD"), "$1,234,567.89");
        assert_eq!(money(-5000, "EUR"), "-€50.00");
        assert_eq!(money(99, "INR"), "₹0.99");
        assert_eq!(money(100_000_000_00, "INR"), "₹10,00,00,000.00");
        assert_eq!(money(12345, "AED"), "AED 123.45");
    }

    #[test]
    fn short_amounts() {
        assert_eq!(short_money(3125505500, "INR"), "₹3.13 Cr");
        assert_eq!(short_money(45000000, "INR"), "₹4.5 L");
        assert_eq!(short_money(2000000000, "INR"), "₹2 Cr");
        assert_eq!(short_money(174905278, "USD"), "$1.75M");
        assert_eq!(short_money(25000000, "EUR"), "€250K");
        assert_eq!(short_money(950000, "USD"), "$9,500");
        assert_eq!(short_money(1234500, "INR"), "₹12,345");
    }
}
