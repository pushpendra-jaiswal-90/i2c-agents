//! Which format is this? Decided from the content, not the file name, so a bank file, an upload or a pushed event
//! is read whatever it is called. The name is only a tie-breaker for formats with no signature (BAI2 vs CSV).
use schemars::JsonSchema;
use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema, PartialEq)]
pub struct Detection {
    /// bai2 | camt | pacs.008 | mt940 | mt103 | json | csv | edi820 | pain.002 | pain.001, or none.
    pub format: Option<String>,
    /// Does this format carry incoming payments? (edi820 is remittance only; pain.* are AP files.)
    pub receipts: bool,
    pub reason: String,
}

fn found(f: &str, receipts: bool, reason: &str) -> Detection {
    Detection { format: Some(f.into()), receipts, reason: reason.into() }
}

/// XML root message: the first element inside <Document>, or the root itself.
fn xml_message(text: &str) -> Option<String> {
    let doc = roxmltree::Document::parse(text).ok()?;
    let root = doc.root_element();
    let msg = if root.tag_name().name() == "Document" { root.children().find(|c| c.is_element())? } else { root };
    Some(msg.tag_name().name().to_string())
}

pub fn detect(name: &str, text: &str) -> Detection {
    let t = text.trim_start_matches('\u{feff}').trim_start();
    let lower = name.to_ascii_lowercase();
    if t.is_empty() {
        return Detection { format: None, receipts: false, reason: "empty".into() };
    }
    if t.starts_with('<') {
        return match xml_message(t).as_deref() {
            Some("BkToCstmrStmt") => found("camt", true, "ISO 20022 camt.053 statement"),
            Some("BkToCstmrAcctRpt") => found("camt", true, "ISO 20022 camt.052 intraday report"),
            Some("BkToCstmrDbtCdtNtfctn") => found("camt", true, "ISO 20022 camt.054 credit/debit notification"),
            Some("FIToFICstmrCdtTrf") => found("pacs.008", true, "ISO 20022 pacs.008 customer credit transfer"),
            Some("CstmrPmtStsRpt") => found("pain.002", false, "ISO 20022 pain.002 payment status (AP)"),
            Some("CstmrCdtTrfInitn") => found("pain.001", false, "ISO 20022 pain.001 payment initiation (AP, outgoing)"),
            Some(other) => Detection { format: None, receipts: false, reason: format!("XML message {other} is not a format we read") },
            None => Detection { format: None, receipts: false, reason: "XML that does not parse".into() },
        };
    }
    if (t.starts_with('{') && !t.starts_with("{1:")) || t.starts_with('[') {
        return found("json", true, "JSON notification (UPI PSP or bank API)");
    }
    let head: String = t.chars().take(2000).collect();
    if head.contains("{2:O103") || head.contains("{2:I103") { return found("mt103", true, "SWIFT MT103"); }
    if head.contains("{2:O940") || head.contains("{2:O942") || head.contains("{2:I940") || head.contains("{2:I942") {
        return found("mt940", true, "SWIFT MT940/942 statement");
    }
    if head.contains(":20:") && (head.contains(":60F:") || head.contains(":34F:") || head.contains(":25:")) && !head.contains(":32A:") {
        return found("mt940", true, "SWIFT MT940/942 statement");
    }
    if head.contains(":20:") && head.contains(":32A:") && head.contains(":59") { return found("mt103", true, "SWIFT MT103"); }
    if head.starts_with("ISA") || head.contains("ST*820") { return found("edi820", false, "EDI 820 remittance advice"); }
    if head.starts_with("01,") && head.contains("\n02,") { return found("bai2", true, "BAI2"); }
    if lower.ends_with(".bai") || lower.ends_with(".bai2") { return found("bai2", true, "BAI2 (by name)"); }
    // Indian net-banking exports open with a few title lines (account name, number, period) before the header row.
    let tabular = head.lines().filter(|l| !l.trim().is_empty()).take(12)
        .any(|l| [',', ';', '\t', '|'].iter().any(|d| l.matches(*d).count() >= 2));
    if tabular || lower.ends_with(".csv") || lower.ends_with(".tsv") {
        return found("csv", true, "bank CSV/TSV export");
    }
    Detection { format: None, receipts: false, reason: "not a bank statement, notification or payment message we read".into() }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn by_content() {
        assert_eq!(detect("x.dat", "<?xml version=\"1.0\"?><Document xmlns=\"urn:iso:std:iso:20022:tech:xsd:camt.054.001.08\"><BkToCstmrDbtCdtNtfctn/></Document>").format.as_deref(), Some("camt"));
        assert_eq!(detect("in", "<Document><FIToFICstmrCdtTrf/></Document>").format.as_deref(), Some("pacs.008"));
        assert!(!detect("in", "<Document><CstmrPmtStsRpt/></Document>").receipts);
        assert_eq!(detect("hook", r#"{"rrn":"1","amount":"2"}"#).format.as_deref(), Some("json"));
        assert_eq!(detect("a.txt", "{1:F01BANK}{2:O103...}{4:\n:20:X\n-}").format.as_deref(), Some("mt103"));
        assert_eq!(detect("stmt", ":20:S1\n:25:123\n:60F:C261215INR0,\n:61:2612151215CR100,NTRFX//Y\n").format.as_deref(), Some("mt940"));
        assert_eq!(detect("f", "01,BANK,ACME,261215\n02,ACME\n").format.as_deref(), Some("bai2"));
        assert_eq!(detect("export", "Date,Narration,Ref,Deposit\n").format.as_deref(), Some("csv"));
        assert_eq!(detect("", "FIRM NAME\nAccount No : 1\n\nDate,Narration,Ref,Deposit\n").format.as_deref(), Some("csv"));
        assert_eq!(detect("r.820", "ISA*00*...").format.as_deref(), Some("edi820"));
        assert_eq!(detect("notes.md", "hello world").format, None);
        assert_eq!(detect("e", "").format, None);
    }
}
