//! Minimal BAI2 parser: reads 16 (transaction detail) records as incoming payments.
//! Format per record: 16,type_code,amount_cents,funds_type,bank_ref,customer_ref,text/
use schemars::JsonSchema;
use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema, PartialEq)]
pub struct BankItem {
    /// Bank reference, unique per payment. Remittances point at it.
    pub bank_ref: String,
    /// Customer (payer) id from the customer-reference field.
    pub customer_id: String,
    pub amount_cents: i64,
    pub type_code: String,
    pub text: String,
    pub as_of_date: String,
}

pub fn parse(content: &str) -> Result<Vec<BankItem>, String> {
    let mut items = Vec::new();
    let mut as_of = String::new();
    let mut saw_header = false;
    for (n, raw) in content.lines().enumerate() {
        let line = raw.trim().trim_end_matches('/');
        if line.is_empty() {
            continue;
        }
        let f: Vec<&str> = line.split(',').collect();
        match f[0] {
            "01" => saw_header = true,
            "02" => as_of = f.get(4).unwrap_or(&"").to_string(),
            "16" => {
                if f.len() < 6 {
                    return Err(format!("line {}: 16 record has {} fields", n + 1, f.len()));
                }
                let amount_cents: i64 = f[2]
                    .parse()
                    .map_err(|_| format!("line {}: bad amount {}", n + 1, f[2]))?;
                items.push(BankItem {
                    bank_ref: f[4].to_string(),
                    customer_id: f[5].to_string(),
                    amount_cents,
                    type_code: f[1].to_string(),
                    text: f.get(6..).map(|t| t.join(",")).unwrap_or_default(),
                    as_of_date: as_of.clone(),
                });
            }
            "03" | "49" | "88" | "98" | "99" => {}
            other => return Err(format!("line {}: unknown record {other}", n + 1)),
        }
    }
    if !saw_header {
        return Err("missing 01 file header".into());
    }
    Ok(items)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn parses_detail_records() {
        let f = "01,BANK,ACME,261216,0800,1,,,2/\n02,ACME,BANK,1,261215,,USD,2/\n03,123,USD/\n16,165,48731042,0,BREF0001,CUST-01,ACH CREDIT/\n49,48731042,1/\n98,48731042,1,4/\n99,48731042,1,6/\n";
        let items = parse(f).unwrap();
        assert_eq!(items.len(), 1);
        assert_eq!(items[0].amount_cents, 48_731_042);
        assert_eq!(items[0].customer_id, "CUST-01");
        assert_eq!(items[0].as_of_date, "261215");
    }
    #[test]
    fn rejects_garbage() {
        assert!(parse("hello").is_err());
    }
}
