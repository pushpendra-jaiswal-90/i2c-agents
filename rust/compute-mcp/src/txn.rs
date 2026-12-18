//! One normalized bank transaction, whatever format or bank it came from.
//! Every parser (BAI2, ISO 20022 camt, SWIFT MT940/942/103, UPI, Indian bank CSV) produces these.
use schemars::JsonSchema;
use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Default, Serialize, Deserialize, JsonSchema, PartialEq)]
pub struct BankTxn {
    /// Unique reference for this payment: UTR, UETR, end-to-end id or bank reference.
    pub bank_ref: String,
    /// Our account the money landed in (or left from).
    pub account: String,
    pub currency: String,
    /// Positive minor units (paise, cents).
    pub amount_cents: i64,
    /// CRDT (money in, AR) or DBIT (money out, AP).
    pub direction: String,
    pub booking_date: String,
    pub value_date: String,
    /// NEFT | RTGS | IMPS | UPI | NACH | CHEQUE | SWIFT | SEPA | ACH | FEDWIRE | BOOK | OTHER
    pub rail: String,
    /// Indian Unique Transaction Reference (NEFT/RTGS/IMPS) or UPI RRN.
    pub utr: Option<String>,
    pub end_to_end_id: Option<String>,
    /// SWIFT gpi UETR.
    pub uetr: Option<String>,
    pub counterparty_name: Option<String>,
    pub counterparty_account: Option<String>,
    /// IFSC (India) or BIC.
    pub counterparty_bank: Option<String>,
    pub vpa: Option<String>,
    /// Virtual account the payer was given (collections VA), when the bank reports one.
    pub virtual_account: Option<String>,
    /// Bank charges taken out of this payment, minor units (SWIFT :71F:, camt Chrgs).
    pub charges_cents: i64,
    /// Customer id when the file states it directly (BAI2 customer ref). Otherwise resolve
    /// from virtual_account / vpa / counterparty_account with erp-ar/resolve_payer.
    pub customer_id: Option<String>,
    /// Free text: narration, :86:, Ustrd, UPI note.
    pub narrative: String,
    /// bai2 | camt.053 | camt.052 | camt.054 | mt940 | mt942 | mt103 | upi | csv:<profile>
    pub source_format: String,
    pub source_file: Option<String>,
    /// Other reports of this same payment that were folded into this one (e.g. the webhook first, then the
    /// end-of-day statement): format and file of each.
    #[serde(default)]
    pub also_in: Vec<AlsoIn>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize, JsonSchema, PartialEq)]
pub struct AlsoIn {
    pub source_format: String,
    pub source_file: Option<String>,
}

/// Structured remittance carried inside a bank message (camt.054 Strd, MT103 :70:, UPI note).
#[derive(Debug, Clone, Default, Serialize, Deserialize, JsonSchema, PartialEq)]
pub struct EmbeddedRemittance {
    pub bank_ref: String,
    pub lines: Vec<crate::edi820::RemittanceLine>,
}
