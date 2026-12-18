//! SWIFT MT (FIN) messages that banks still send for statements and legacy payments.
//!   MT940 customer statement, MT942 interim report  -> BankTxn
//!   MT103 single customer credit transfer           -> BankTxn (+ remittance from :70:)
//! Cross-border payments moved to ISO 20022 (pain.001/pacs.008, CBPR+) in Nov 2025; MT940 stays common
//! for statements, including at Indian banks, so both are supported.
use crate::edi820::RemittanceLine;
use crate::money::{exponent, parse_minor};
use crate::txn::{BankTxn, EmbeddedRemittance};

/// Split block 4 into (tag, value) pairs; values may span lines.
fn fields(msg: &str) -> Vec<(String, String)> {
    let body = match msg.find("{4:") {
        Some(i) => {
            let rest = &msg[i + 3..];
            rest.split("\n-}").next().unwrap_or(rest).trim_end_matches("-}").to_string()
        }
        None => msg.to_string(),
    };
    let mut out: Vec<(String, String)> = vec![];
    for line in body.lines() {
        let l = line.trim_end_matches('\r');
        if l.starts_with(':') {
            if let Some(end) = l[1..].find(':') {
                out.push((l[1..end + 1].to_string(), l[end + 2..].to_string()));
                continue;
            }
        }
        if l == "-" || l.is_empty() {
            continue;
        }
        if let Some(last) = out.last_mut() {
            last.1.push('\n');
            last.1.push_str(l);
        }
    }
    out
}

fn yymmdd(s: &str) -> String {
    if s.len() < 6 { return String::new(); }
    format!("20{}-{}-{}", &s[0..2], &s[2..4], &s[4..6])
}

/// Parse an MT940 or MT942 (one or many messages in a file).
pub fn parse_mt940(content: &str) -> Result<Vec<BankTxn>, String> {
    let kind = if content.contains(":34F:") || content.contains("{2:I942") || content.contains("{2:O942") { "mt942" } else { "mt940" };
    let mut out = vec![];
    let mut account = String::new();
    let mut currency = String::from("INR");
    let fs = fields(content);
    if !fs.iter().any(|(t, _)| t == "20") {
        return Err("missing :20: transaction reference".into());
    }
    let mut i = 0;
    while i < fs.len() {
        let (tag, val) = (&fs[i].0, &fs[i].1);
        match tag.as_str() {
            "25" => account = val.trim().to_string(),
            "60F" | "60M" => {
                // C261214INR1000000,00
                if val.len() >= 10 { currency = val[7..10].to_string(); }
            }
            "34F" => {
                if val.len() >= 3 { currency = val[0..3].to_string(); }
            }
            "61" => {
                let mut t = parse_61(val, &currency).map_err(|e| format!(":61: {e} in '{val}'"))?;
                t.account = account.clone();
                t.source_format = kind.into();
                if let Some((nt, nv)) = fs.get(i + 1) {
                    if nt == "86" {
                        t.narrative = nv.replace('\n', " ");
                        i += 1;
                    }
                }
                crate::narration::enrich(&mut t);
                if t.bank_ref.is_empty() {
                    t.bank_ref = format!("{}-{}", t.booking_date, out.len() + 1);
                }
                out.push(t);
            }
            _ => {}
        }
        i += 1;
    }
    Ok(out)
}

/// :61: YYMMDD[MMDD]{C|D|RC|RD}[funds code]amount N|F|S xxx customerref[//bankref][\nsupplementary]
fn parse_61(v: &str, ccy: &str) -> Result<BankTxn, String> {
    let first = v.lines().next().unwrap_or("");
    let b = first.as_bytes();
    if b.len() < 10 { return Err("too short".into()); }
    let value_date = yymmdd(&first[0..6]);
    let mut p = 6;
    let mut booking_date = value_date.clone();
    if b.len() > p + 4 && b[p..p + 4].iter().all(u8::is_ascii_digit) {
        booking_date = format!("{}-{}-{}", &value_date[0..4], &first[p..p + 2], &first[p + 2..p + 4]);
        p += 4;
    }
    let (dir, n) = if first[p..].starts_with("RC") { ("DBIT", 2) } else if first[p..].starts_with("RD") { ("CRDT", 2) }
        else if first[p..].starts_with('C') { ("CRDT", 1) } else if first[p..].starts_with('D') { ("DBIT", 1) }
        else { return Err("no debit/credit mark".into()) };
    p += n;
    if b.get(p).is_some_and(|c| c.is_ascii_alphabetic()) { p += 1; } // funds code (3rd currency letter)
    let amt_end = first[p..].find(|c: char| !(c.is_ascii_digit() || c == ',')).map(|x| p + x).ok_or("no amount end")?;
    let amount = parse_minor(&first[p..amt_end], exponent(ccy))?;
    p = amt_end;
    let ttype = first.get(p..p + 4).unwrap_or("").to_string();
    p += 4.min(first.len() - p);
    let refs = &first[p..];
    let (cust_ref, bank_ref) = match refs.split_once("//") { Some((a, b)) => (a.to_string(), b.to_string()), None => (refs.to_string(), String::new()) };
    let supp = v.lines().nth(1).unwrap_or("").to_string();
    let r = if bank_ref.is_empty() { cust_ref.clone() } else { bank_ref.clone() };
    Ok(BankTxn {
        bank_ref: if r == "NONREF" { String::new() } else { r },
        currency: ccy.into(), amount_cents: amount, direction: dir.into(),
        booking_date, value_date, rail: match &ttype[1..] { "CHK" => "CHEQUE".into(), _ => "OTHER".into() },
        utr: if cust_ref != "NONREF" && !cust_ref.is_empty() { Some(cust_ref) } else { None },
        narrative: supp, ..Default::default()
    })
}

/// Parse an MT103. Returns the incoming payment and any invoice numbers from :70: (/INV/ or /RFB/).
pub fn parse_mt103(content: &str) -> Result<(BankTxn, Option<EmbeddedRemittance>), String> {
    let fs = fields(content);
    let get = |t: &str| fs.iter().find(|(k, _)| k == t).map(|(_, v)| v.clone());
    let a32 = get("32A").ok_or("missing :32A:")?;
    if a32.len() < 10 { return Err(":32A: too short".into()); }
    let ccy = a32[6..9].to_string();
    let amount = parse_minor(&a32[9..], exponent(&ccy))?;
    let uetr = content.find("{121:").map(|i| content[i + 5..].split('}').next().unwrap_or("").to_string());
    let party = |v: Option<String>| -> (Option<String>, Option<String>) {
        let Some(v) = v else { return (None, None) };
        let mut lines = v.lines();
        let first = lines.next().unwrap_or("");
        if let Some(acct) = first.strip_prefix('/') {
            (Some(acct.to_string()), lines.next().map(str::to_string))
        } else {
            (None, Some(first.to_string()))
        }
    };
    let (dacct, dname) = party(get("50K").or(get("50F")).or(get("50A")));
    let charges: i64 = fs.iter().filter(|(k, _)| k == "71F").filter_map(|(_, v)| {
        if v.len() > 3 { parse_minor(&v[3..], exponent(&v[..3])).ok() } else { None }
    }).sum();
    let remit = get("70").unwrap_or_default().replace('\n', "");
    let mut t = BankTxn {
        bank_ref: uetr.clone().unwrap_or_else(|| get("20").unwrap_or_default()),
        currency: ccy.clone(), amount_cents: amount, direction: "CRDT".into(),
        value_date: yymmdd(&a32[0..6]), booking_date: yymmdd(&a32[0..6]), rail: "SWIFT".into(), uetr,
        end_to_end_id: get("20"), counterparty_name: dname, counterparty_account: dacct,
        counterparty_bank: get("52A").map(|s| s.trim().to_string()), charges_cents: charges,
        narrative: remit.clone(), source_format: "mt103".into(), ..Default::default()
    };
    t.account = party(get("59")).0.unwrap_or_default();
    let invs: Vec<String> = remit.split('/').map(str::trim).collect::<Vec<_>>()
        .windows(2).filter(|w| w[0] == "INV" || w[0] == "RFB").flat_map(|w| w[1].split(',').map(|s| s.trim().to_string()).collect::<Vec<_>>())
        .filter(|s| !s.is_empty()).collect();
    let rem = if invs.len() == 1 {
        // A single invoice: the payer intended to pay the instructed amount (:33B:) for it.
        let instructed = get("33B").and_then(|v| parse_minor(&v[3..], exponent(&v[..3])).ok()).unwrap_or(amount + charges);
        Some(EmbeddedRemittance { bank_ref: t.bank_ref.clone(), lines: vec![RemittanceLine {
            invoice_ref: invs[0].clone(), paid_cents: instructed, invoice_amount_cents: instructed, adjustments: vec![] }] })
    } else { None };
    Ok((t, rem))
}

#[cfg(test)]
mod tests {
    use super::*;
    pub const MT940: &str = "{1:F01I2CSUPPLXXXX0000000000}{2:O9401200261215HDFCINBBXXXX00000000002612151200N}{4:
:20:STMT261215
:25:50200012345678
:28C:00001/001
:60F:C261214INR1000000,00
:61:2612151215C59000,00NTRFHDFCN52026121500000002//B1
:86:NEFT-HDFCN52026121500000002-SHREE TRADERS-INV-IN-1002
:61:2612151215C25000,00NTRF634912345678//B2
:86:UPI/634912345678/shree@okicici/INV-IN-1003
:61:2612151215D1500,00NCHGNONREF//B3
:86:BANK CHARGES
:62F:C261215INR1082500,00
-}";

    #[test]
    fn mt940() {
        let t = parse_mt940(MT940).unwrap();
        assert_eq!(t.len(), 3);
        assert_eq!(t[0].amount_cents, 5_900_000);
        assert_eq!(t[0].rail, "NEFT");
        assert_eq!(t[0].utr.as_deref(), Some("HDFCN52026121500000002"));
        assert_eq!(t[1].vpa.as_deref(), Some("shree@okicici"));
        assert_eq!(t[2].direction, "DBIT");
        assert_eq!(t[0].account, "50200012345678");
    }

    #[test]
    fn mt103() {
        let m = "{1:F01I2CSUPPLXXXX0000000000}{2:O1031200261215CHASUS33XXXX00000000002612151200N}{3:{121:8a562c67-ca16-48ba-b074-65581be6f002}}{4:
:20:GLOBEX-7781
:23B:CRED
:32A:261215USD9975,00
:33B:USD10000,00
:50K:/US123456789
GLOBEX INC
:52A:CHASUS33
:59:/GB82WEST12345698765432
ACME FOODS UK LTD
:70:/INV/INV-US-2002
:71A:SHA
:71F:USD25,00
-}";
        let (t, r) = parse_mt103(m).unwrap();
        assert_eq!(t.amount_cents, 997_500);
        assert_eq!(t.charges_cents, 2500);
        assert_eq!(t.bank_ref, "8a562c67-ca16-48ba-b074-65581be6f002");
        assert_eq!(t.counterparty_name.as_deref(), Some("GLOBEX INC"));
        let r = r.unwrap();
        assert_eq!(r.lines[0].invoice_ref, "INV-US-2002");
        assert_eq!(r.lines[0].paid_cents, 1_000_000);
    }
}
