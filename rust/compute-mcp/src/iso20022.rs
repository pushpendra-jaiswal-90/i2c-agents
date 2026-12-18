//! ISO 20022: the format SWIFT cross-border (CBPR+), SEPA, and most Indian and international banks'
//! host-to-host channels speak.
//!   camt.052 (intraday report), camt.053 (statement), camt.054 (debit/credit notification)  -> BankTxn
//!   camt.054 / camt.053 structured remittance (RmtInf/Strd)                                  -> RemittanceLine
//!   pain.001.001.09 (customer credit transfer initiation, for AP payment runs)              <- PaymentBatch
//!   pain.002.001.10 (payment status report)                                                 -> PaymentStatus
use crate::edi820::{Adjustment, RemittanceLine};
use crate::money::{exponent, format_minor, parse_minor};
use crate::txn::{BankTxn, EmbeddedRemittance};
use roxmltree::{Document, Node};
use schemars::JsonSchema;
use serde::{Deserialize, Serialize};

fn child<'a>(n: Node<'a, 'a>, name: &str) -> Option<Node<'a, 'a>> {
    n.children().find(|c| c.is_element() && c.tag_name().name() == name)
}
fn path<'a>(n: Node<'a, 'a>, p: &[&str]) -> Option<Node<'a, 'a>> {
    let mut cur = n;
    for s in p {
        cur = child(cur, s)?;
    }
    Some(cur)
}
fn text(n: Node, p: &[&str]) -> Option<String> {
    path(n, p).and_then(|x| x.text()).map(|s| s.trim().to_string()).filter(|s| !s.is_empty())
}
fn all<'a>(n: Node<'a, 'a>, name: &'a str) -> impl Iterator<Item = Node<'a, 'a>> {
    n.children().filter(move |c| c.is_element() && c.tag_name().name() == name)
}
fn amount(n: Node) -> Result<(i64, String), String> {
    let ccy = n.attribute("Ccy").unwrap_or("XXX").to_string();
    let v = parse_minor(n.text().unwrap_or(""), exponent(&ccy))?;
    Ok((v, ccy))
}
fn date(n: Node) -> String {
    text(n, &["Dt"]).or_else(|| text(n, &["DtTm"]).map(|s| s[..10.min(s.len())].to_string())).unwrap_or_default()
}

/// Map ISO bank transaction codes / local instruments to a rail.
fn rail_of(tx: Node, ntry: Node) -> String {
    let li = text(tx, &["LclInstrm", "Prtry"]).or_else(|| text(tx, &["LclInstrm", "Cd"]))
        .or_else(|| text(tx, &["BkTxCd", "Prtry", "Cd"])).or_else(|| text(ntry, &["BkTxCd", "Prtry", "Cd"]))
        .unwrap_or_default().to_ascii_uppercase();
    for r in ["NEFT", "RTGS", "IMPS", "UPI", "NACH", "SEPA", "ACH", "FEDWIRE", "CHEQUE"] {
        if li.contains(r) {
            return r.into();
        }
    }
    let fam = text(ntry, &["BkTxCd", "Domn", "Fmly", "SubFmlyCd"]).unwrap_or_default();
    match fam.as_str() {
        "XBCT" | "XBDD" => "SWIFT".into(),
        "ESCT" | "DMCT" | "BOOK" => if fam == "BOOK" { "BOOK".into() } else { "OTHER".into() },
        "CCHQ" | "CQRV" => "CHEQUE".into(),
        _ => "OTHER".into(),
    }
}

/// Parse a camt.052 / camt.053 / camt.054 document into transactions (one per TxDtls, or per Ntry if none)
/// and any structured remittance inside them.
pub fn parse_camt(xml: &str) -> Result<(Vec<BankTxn>, Vec<EmbeddedRemittance>), String> {
    let doc = Document::parse(xml).map_err(|e| format!("xml: {e}"))?;
    let root = doc.root_element();
    let msg = root.children().find(|c| c.is_element()).ok_or("empty Document")?;
    let (kind, block) = match msg.tag_name().name() {
        "BkToCstmrStmt" => ("camt.053", "Stmt"),
        "BkToCstmrAcctRpt" => ("camt.052", "Rpt"),
        "BkToCstmrDbtCdtNtfctn" => ("camt.054", "Ntfctn"),
        other => return Err(format!("not a camt.052/053/054 message: {other}")),
    };
    let mut txns = vec![];
    let mut rems = vec![];
    for st in all(msg, block) {
        let acct = text(st, &["Acct", "Id", "IBAN"]).or_else(|| text(st, &["Acct", "Id", "Othr", "Id"])).unwrap_or_default();
        for ntry in all(st, "Ntry") {
            let (amt, ccy) = amount(child(ntry, "Amt").ok_or("Ntry without Amt")?)?;
            let dir = text(ntry, &["CdtDbtInd"]).unwrap_or_default();
            let booking = path(ntry, &["BookgDt"]).map(date).unwrap_or_default();
            let value = path(ntry, &["ValDt"]).map(date).unwrap_or_default();
            let ntry_ref = text(ntry, &["AcctSvcrRef"]).or_else(|| text(ntry, &["NtryRef"])).unwrap_or_default();
            let ntry_charges: i64 = path(ntry, &["Chrgs"]).map(|c| all(c, "Rcrd").filter_map(|r| child(r, "Amt")).filter_map(|a| amount(a).ok()).map(|(v, _)| v).sum()).unwrap_or(0);
            let details: Vec<Node> = path(ntry, &["NtryDtls"]).map(|d| all(d, "TxDtls").collect()).unwrap_or_default();
            let txs: Vec<Option<Node>> = if details.is_empty() { vec![None] } else { details.into_iter().map(Some).collect() };
            for tx in txs {
                let mut t = BankTxn {
                    account: acct.clone(), currency: ccy.clone(), amount_cents: amt, direction: dir.clone(),
                    booking_date: booking.clone(), value_date: value.clone(), source_format: kind.into(),
                    charges_cents: ntry_charges, ..Default::default()
                };
                if let Some(tx) = tx {
                    if let Some(a) = path(tx, &["AmtDtls", "TxAmt", "Amt"]).or_else(|| child(tx, "Amt")) {
                        let (v, c) = amount(a)?;
                        t.amount_cents = v;
                        t.currency = c;
                    }
                    let credit = dir == "CRDT";
                    let party = if credit { "Dbtr" } else { "Cdtr" };
                    let pacct = if credit { "DbtrAcct" } else { "CdtrAcct" };
                    let agent = if credit { "DbtrAgt" } else { "CdtrAgt" };
                    t.end_to_end_id = text(tx, &["Refs", "EndToEndId"]).filter(|s| s != "NOTPROVIDED");
                    t.uetr = text(tx, &["Refs", "UETR"]);
                    t.utr = text(tx, &["Refs", "ClrSysRef"]).or_else(|| text(tx, &["Refs", "TxId"]));
                    t.counterparty_name = text(tx, &["RltdPties", party, "Pty", "Nm"]).or_else(|| text(tx, &["RltdPties", party, "Nm"]));
                    t.counterparty_account = text(tx, &["RltdPties", pacct, "Id", "IBAN"]).or_else(|| text(tx, &["RltdPties", pacct, "Id", "Othr", "Id"]));
                    t.vpa = text(tx, &["RltdPties", pacct, "Prxy", "Id"]);
                    t.counterparty_bank = text(tx, &["RltdAgts", agent, "FinInstnId", "BICFI"])
                        .or_else(|| text(tx, &["RltdAgts", agent, "FinInstnId", "ClrSysMmbId", "MmbId"]));
                    t.virtual_account = text(tx, &["RltdPties", if credit { "Cdtr" } else { "Dbtr" }, "Pty", "Id", "OrgId", "Othr", "Id"])
                        .or_else(|| text(tx, &["RltdPties", if credit { "CdtrAcct" } else { "DbtrAcct" }, "Id", "Othr", "Id"]));
                    let tx_charges: i64 = path(tx, &["Chrgs"]).map(|c| all(c, "Rcrd").filter_map(|r| child(r, "Amt")).filter_map(|a| amount(a).ok()).map(|(v, _)| v).sum()).unwrap_or(0);
                    if tx_charges > 0 { t.charges_cents = tx_charges; }
                    t.rail = rail_of(tx, ntry);
                    if let Some(ri) = child(tx, "RmtInf") {
                        t.narrative = all(ri, "Ustrd").filter_map(|u| u.text()).collect::<Vec<_>>().join(" ");
                        let lines = strd_lines(ri, &t.currency)?;
                        if !lines.is_empty() {
                            rems.push(EmbeddedRemittance { bank_ref: String::new(), lines });
                        }
                    }
                    if t.narrative.is_empty() {
                        t.narrative = text(tx, &["AddtlTxInf"]).unwrap_or_default();
                    }
                } else {
                    t.rail = rail_of(ntry, ntry);
                    t.narrative = text(ntry, &["AddtlNtryInf"]).unwrap_or_default();
                }
                crate::narration::enrich(&mut t);
                t.bank_ref = t.uetr.clone().or(t.utr.clone()).or(t.end_to_end_id.clone())
                    .unwrap_or_else(|| if ntry_ref.is_empty() { format!("{kind}-{}", txns.len() + 1) } else { ntry_ref.clone() });
                if let Some(r) = rems.last_mut() {
                    if r.bank_ref.is_empty() { r.bank_ref = t.bank_ref.clone(); }
                }
                txns.push(t);
            }
        }
    }
    Ok((txns, rems))
}

/// RmtInf/Strd blocks -> remittance lines. Adjustments come from RfrdDocAmt/AdjstmntAmtAndRsn
/// and from DscntApldAmt / TaxAmt (TDS) when present.
fn strd_lines(ri: Node, ccy: &str) -> Result<Vec<RemittanceLine>, String> {
    let exp = exponent(ccy);
    let mut out = vec![];
    for s in all(ri, "Strd") {
        let Some(inv) = text(s, &["RfrdDocInf", "Nb"]) else { continue };
        let amts = child(s, "RfrdDocAmt");
        let get = |name: &str| -> Result<i64, String> {
            match amts.and_then(|a| child(a, name)) {
                Some(n) => parse_minor(n.text().unwrap_or("0"), exp),
                None => Ok(0),
            }
        };
        let due = get("DuePyblAmt")?;
        let paid = get("RmtdAmt")?;
        let mut adjustments = vec![];
        if let Some(a) = amts {
            for adj in all(a, "AdjstmntAmtAndRsn") {
                let v = path(adj, &["Amt"]).map(|n| parse_minor(n.text().unwrap_or("0"), exp)).transpose()?.unwrap_or(0);
                let rsn = text(adj, &["Rsn"]).unwrap_or_else(|| "ADJ".into());
                adjustments.push(Adjustment { amount_cents: v.abs(), reason_code: rsn });
            }
            for dsc in all(a, "DscntApldAmt") {
                let v = path(dsc, &["Amt"]).map(|n| parse_minor(n.text().unwrap_or("0"), exp)).transpose()?.unwrap_or(0);
                adjustments.push(Adjustment { amount_cents: v.abs(), reason_code: text(dsc, &["Tp", "Cd"]).unwrap_or_else(|| "DISCOUNT".into()) });
            }
            for tax in all(a, "TaxAmt") {
                let v = path(tax, &["Amt"]).map(|n| parse_minor(n.text().unwrap_or("0"), exp)).transpose()?.unwrap_or(0);
                // In India the TaxAmt a customer withholds on a receivable is TDS.
                adjustments.push(Adjustment { amount_cents: v.abs(), reason_code: text(tax, &["Tp", "Cd"]).unwrap_or_else(|| "TDS".into()) });
            }
        }
        out.push(RemittanceLine { invoice_ref: inv, paid_cents: paid, invoice_amount_cents: if due > 0 { due } else { paid }, adjustments });
    }
    Ok(out)
}

// ---------------- pain.001 (AP payment runs) ----------------

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema)]
pub struct Party {
    pub name: String,
    /// IBAN, or a domestic account number.
    pub account: String,
    /// BIC (international) or IFSC (India).
    pub bank_id: String,
    pub country: String,
    /// UPI VPA, for UPI payouts.
    #[serde(default)]
    pub vpa: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema)]
pub struct PaymentInstruction {
    /// Our id for this payment; becomes EndToEndId so pain.002 and the bank statement come back to it.
    pub end_to_end_id: String,
    pub amount_cents: i64,
    pub currency: String,
    pub creditor: Party,
    /// NEFT | RTGS | IMPS | UPI | SWIFT | SEPA | ACH
    pub rail: String,
    /// Invoice numbers paid, for the creditor's cash application.
    pub invoice_refs: Vec<String>,
    /// SHAR (default), DEBT (we pay all charges, "OUR") or CRED.
    #[serde(default)]
    pub charge_bearer: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema)]
pub struct PaymentBatch {
    pub message_id: String,
    pub created_at: String,
    pub execution_date: String,
    pub debtor: Party,
    pub payments: Vec<PaymentInstruction>,
}

fn esc(s: &str) -> String {
    s.replace('&', "&amp;").replace('<', "&lt;").replace('>', "&gt;").replace('"', "&quot;").replace('\'', "&apos;")
}

fn agent_xml(bank_id: &str, country: &str) -> String {
    if bank_id.len() == 11 && &bank_id[4..5] == "0" && country == "IN" {
        // IFSC goes in the clearing-system member id (India Financial System Code).
        format!("<FinInstnId><ClrSysMmbId><ClrSysId><Cd>INFSC</Cd></ClrSysId><MmbId>{}</MmbId></ClrSysMmbId></FinInstnId>", esc(bank_id))
    } else {
        format!("<FinInstnId><BICFI>{}</BICFI></FinInstnId>", esc(bank_id))
    }
}

fn account_xml(acct: &str) -> String {
    if crate::validate::iban(acct).valid {
        format!("<Id><IBAN>{}</IBAN></Id>", esc(acct))
    } else {
        format!("<Id><Othr><Id>{}</Id></Othr></Id>", esc(acct))
    }
}

/// Build a pain.001.001.09 credit transfer initiation. One PmtInf per rail+currency.
pub fn build_pain001(b: &PaymentBatch) -> Result<String, String> {
    if b.payments.is_empty() {
        return Err("no_payments".into());
    }
    for p in &b.payments {
        if p.amount_cents <= 0 {
            return Err(format!("invalid_amount for {}", p.end_to_end_id));
        }
        if p.end_to_end_id.len() > 35 {
            return Err(format!("end_to_end_id over 35 characters: {}", p.end_to_end_id));
        }
    }
    let total: i64 = b.payments.iter().map(|p| p.amount_cents).sum();
    let mut groups: Vec<((String, String), Vec<&PaymentInstruction>)> = vec![];
    for p in &b.payments {
        let k = (p.rail.clone(), p.currency.clone());
        match groups.iter_mut().find(|(g, _)| *g == k) {
            Some((_, v)) => v.push(p),
            None => groups.push((k, vec![p])),
        }
    }
    let ctrl = |ps: &[&PaymentInstruction], ccy: &str| format_minor(ps.iter().map(|p| p.amount_cents).sum(), exponent(ccy));
    let mut x = String::new();
    x.push_str(r#"<?xml version="1.0" encoding="UTF-8"?>"#);
    x.push_str("\n<Document xmlns=\"urn:iso:std:iso:20022:tech:xsd:pain.001.001.09\"><CstmrCdtTrfInitn>");
    // GrpHdr/CtrlSum is the plain sum of every amount, whatever the currency: scale all to 3 decimals.
    let _ = total;
    let grand3: i64 = b.payments.iter().map(|p| p.amount_cents * 10_i64.pow(3 - exponent(&p.currency))).sum();
    let grand = format_minor(grand3, 3);
    x.push_str(&format!("<GrpHdr><MsgId>{}</MsgId><CreDtTm>{}</CreDtTm><NbOfTxs>{}</NbOfTxs><CtrlSum>{}</CtrlSum><InitgPty><Nm>{}</Nm></InitgPty></GrpHdr>",
        esc(&b.message_id), esc(&b.created_at), b.payments.len(), grand, esc(&b.debtor.name)));
    for (i, ((rail, ccy), ps)) in groups.iter().enumerate() {
        let svc = match rail.as_str() {
            "SEPA" => "<SvcLvl><Cd>SEPA</Cd></SvcLvl>".to_string(),
            "SWIFT" => "<SvcLvl><Cd>URGP</Cd></SvcLvl>".to_string(),
            "RTGS" => "<SvcLvl><Cd>URGP</Cd></SvcLvl><LclInstrm><Prtry>RTGS</Prtry></LclInstrm>".to_string(),
            r => format!("<LclInstrm><Prtry>{}</Prtry></LclInstrm>", esc(r)),
        };
        x.push_str(&format!("<PmtInf><PmtInfId>{}-{}</PmtInfId><PmtMtd>TRF</PmtMtd><NbOfTxs>{}</NbOfTxs><CtrlSum>{}</CtrlSum><PmtTpInf>{}</PmtTpInf><ReqdExctnDt><Dt>{}</Dt></ReqdExctnDt>",
            esc(&b.message_id), i + 1, ps.len(), ctrl(ps, ccy), svc, esc(&b.execution_date)));
        x.push_str(&format!("<Dbtr><Nm>{}</Nm><PstlAdr><Ctry>{}</Ctry></PstlAdr></Dbtr><DbtrAcct>{}</DbtrAcct><DbtrAgt>{}</DbtrAgt>",
            esc(&b.debtor.name), esc(&b.debtor.country), account_xml(&b.debtor.account), agent_xml(&b.debtor.bank_id, &b.debtor.country)));
        for p in ps {
            let bearer = p.charge_bearer.clone().unwrap_or_else(|| "SHAR".into());
            let cdtr_acct = match (&p.creditor.vpa, rail.as_str()) {
                (Some(vpa), "UPI") => format!("<Id><Othr><Id>{}</Id></Othr></Id><Prxy><Tp><Prtry>UPI</Prtry></Tp><Id>{}</Id></Prxy>", esc(vpa), esc(vpa)),
                _ => account_xml(&p.creditor.account),
            };
            let strd: String = p.invoice_refs.iter().map(|r| format!("<Strd><RfrdDocInf><Tp><CdOrPrtry><Cd>CINV</Cd></CdOrPrtry></Tp><Nb>{}</Nb></RfrdDocInf></Strd>", esc(r))).collect();
            x.push_str(&format!("<CdtTrfTxInf><PmtId><EndToEndId>{}</EndToEndId></PmtId><Amt><InstdAmt Ccy=\"{}\">{}</InstdAmt></Amt><ChrgBr>{}</ChrgBr><CdtrAgt>{}</CdtrAgt><Cdtr><Nm>{}</Nm><PstlAdr><Ctry>{}</Ctry></PstlAdr></Cdtr><CdtrAcct>{}</CdtrAcct><RmtInf>{}</RmtInf></CdtTrfTxInf>",
                esc(&p.end_to_end_id), esc(&p.currency), format_minor(p.amount_cents, exponent(&p.currency)), esc(&bearer),
                agent_xml(&p.creditor.bank_id, &p.creditor.country), esc(&p.creditor.name), esc(&p.creditor.country), cdtr_acct, strd));
        }
        x.push_str("</PmtInf>");
    }
    x.push_str("</CstmrCdtTrfInitn></Document>\n");
    Ok(x)
}

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema, PartialEq)]
pub struct PaymentStatus {
    pub original_message_id: String,
    /// Group status: ACCP, ACSC, ACSP, RJCT, PART, PDNG
    pub group_status: Option<String>,
    pub payments: Vec<PaymentStatusLine>,
}

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema, PartialEq)]
pub struct PaymentStatusLine {
    pub end_to_end_id: String,
    pub status: String,
    pub reason_code: Option<String>,
    pub reason_text: Option<String>,
    /// UTR or bank reference the bank assigned, when given.
    pub bank_ref: Option<String>,
}

/// Parse a pain.002 payment status report.
pub fn parse_pain002(xml: &str) -> Result<PaymentStatus, String> {
    let doc = Document::parse(xml).map_err(|e| format!("xml: {e}"))?;
    let msg = doc.root_element().children().find(|c| c.is_element()).ok_or("empty Document")?;
    if msg.tag_name().name() != "CstmrPmtStsRpt" {
        return Err(format!("not a pain.002 message: {}", msg.tag_name().name()));
    }
    let og = child(msg, "OrgnlGrpInfAndSts").ok_or("missing OrgnlGrpInfAndSts")?;
    let mut out = PaymentStatus {
        original_message_id: text(og, &["OrgnlMsgId"]).unwrap_or_default(),
        group_status: text(og, &["GrpSts"]),
        payments: vec![],
    };
    for pi in all(msg, "OrgnlPmtInfAndSts") {
        for tx in all(pi, "TxInfAndSts") {
            out.payments.push(PaymentStatusLine {
                end_to_end_id: text(tx, &["OrgnlEndToEndId"]).unwrap_or_default(),
                status: text(tx, &["TxSts"]).unwrap_or_default(),
                reason_code: text(tx, &["StsRsnInf", "Rsn", "Cd"]).or_else(|| text(tx, &["StsRsnInf", "Rsn", "Prtry"])),
                reason_text: text(tx, &["StsRsnInf", "AddtlInf"]),
                bank_ref: text(tx, &["AcctSvcrRef"]).or_else(|| text(tx, &["ClrSysRef"])),
            });
        }
    }
    Ok(out)
}


// ---------------- pacs.008 (incoming cross-border credit, SWIFT CBPR+) ----------------

/// Parse a pacs.008 FI-to-FI customer credit transfer: the message the beneficiary's bank receives for an incoming
/// SWIFT payment (CBPR+, since MT103 retired in Nov 2025). Each CdtTrfTxInf is one receipt for us, the creditor.
/// Charges deducted on the way (ChrgBr SHAR/DEBT, ChrgsInf) are reported in charges_cents.
pub fn parse_pacs008(xml: &str) -> Result<(Vec<BankTxn>, Vec<EmbeddedRemittance>), String> {
    let doc = Document::parse(xml).map_err(|e| format!("xml: {e}"))?;
    let root = doc.root_element();
    let msg = if root.tag_name().name() == "Document" { root.children().find(|c| c.is_element()).ok_or("empty Document")? } else { root };
    if msg.tag_name().name() != "FIToFICstmrCdtTrf" {
        return Err(format!("not a pacs.008 message: {}", msg.tag_name().name()));
    }
    let grp_date = text(msg, &["GrpHdr", "IntrBkSttlmDt"]).unwrap_or_default();
    let mut txns = vec![];
    let mut rems = vec![];
    for tx in all(msg, "CdtTrfTxInf") {
        let (amt, ccy) = amount(child(tx, "IntrBkSttlmAmt").ok_or("CdtTrfTxInf without IntrBkSttlmAmt")?)?;
        let charges: i64 = all(tx, "ChrgsInf").filter_map(|c| child(c, "Amt")).filter_map(|a| amount(a).ok())
            .filter(|(_, c)| *c == ccy).map(|(v, _)| v).sum();
        let date = text(tx, &["IntrBkSttlmDt"]).unwrap_or(grp_date.clone());
        let li = text(tx, &["PmtTpInf", "LclInstrm", "Prtry"]).or_else(|| text(tx, &["PmtTpInf", "LclInstrm", "Cd"])).unwrap_or_default().to_ascii_uppercase();
        let rail = ["NEFT", "RTGS", "IMPS", "SEPA", "FEDWIRE", "ACH"].into_iter().find(|r| li.contains(r)).unwrap_or("SWIFT").to_string();
        let mut t = BankTxn {
            account: text(tx, &["CdtrAcct", "Id", "IBAN"]).or_else(|| text(tx, &["CdtrAcct", "Id", "Othr", "Id"])).unwrap_or_default(),
            currency: ccy.clone(), amount_cents: amt, direction: "CRDT".into(), booking_date: date.clone(), value_date: date,
            rail, end_to_end_id: text(tx, &["PmtId", "EndToEndId"]).filter(|s| s != "NOTPROVIDED"),
            uetr: text(tx, &["PmtId", "UETR"]), utr: text(tx, &["PmtId", "ClrSysRef"]),
            counterparty_name: text(tx, &["Dbtr", "Nm"]),
            counterparty_account: text(tx, &["DbtrAcct", "Id", "IBAN"]).or_else(|| text(tx, &["DbtrAcct", "Id", "Othr", "Id"])),
            counterparty_bank: text(tx, &["DbtrAgt", "FinInstnId", "BICFI"]).or_else(|| text(tx, &["DbtrAgt", "FinInstnId", "ClrSysMmbId", "MmbId"])),
            charges_cents: charges, source_format: "pacs.008".into(), ..Default::default()
        };
        let txid = text(tx, &["PmtId", "TxId"]).or_else(|| text(tx, &["PmtId", "InstrId"]));
        if let Some(ri) = child(tx, "RmtInf") {
            t.narrative = all(ri, "Ustrd").filter_map(|u| u.text()).collect::<Vec<_>>().join(" ");
            let lines = strd_lines(ri, &ccy)?;
            if !lines.is_empty() {
                rems.push(EmbeddedRemittance { bank_ref: String::new(), lines });
            }
        }
        crate::narration::enrich(&mut t);
        t.bank_ref = t.uetr.clone().or(t.utr.clone()).or(t.end_to_end_id.clone()).or(txid)
            .unwrap_or_else(|| format!("pacs008-{}", txns.len() + 1));
        if let Some(r) = rems.last_mut() {
            if r.bank_ref.is_empty() { r.bank_ref = t.bank_ref.clone(); }
        }
        txns.push(t);
    }
    if txns.is_empty() { return Err("pacs.008 without CdtTrfTxInf".into()); }
    Ok((txns, rems))
}

#[cfg(test)]
mod tests {
    use super::*;

    pub const CAMT054: &str = r#"<?xml version="1.0"?>
<Document xmlns="urn:iso:std:iso:20022:tech:xsd:camt.054.001.08"><BkToCstmrDbtCdtNtfctn>
<GrpHdr><MsgId>N1</MsgId><CreDtTm>2026-12-15T10:00:00</CreDtTm></GrpHdr>
<Ntfctn><Id>1</Id><Acct><Id><Othr><Id>50200012345678</Id></Othr></Id></Acct>
<Ntry><Amt Ccy="INR">117882.00</Amt><CdtDbtInd>CRDT</CdtDbtInd><Sts><Cd>BOOK</Cd></Sts>
<BookgDt><Dt>2026-12-15</Dt></BookgDt><ValDt><Dt>2026-12-15</Dt></ValDt><AcctSvcrRef>X1</AcctSvcrRef>
<BkTxCd><Prtry><Cd>NEFT</Cd></Prtry></BkTxCd>
<NtryDtls><TxDtls><Refs><EndToEndId>E2E-1</EndToEndId><ClrSysRef>HDFCN52026121500000001</ClrSysRef></Refs>
<RltdPties><Dbtr><Pty><Nm>Kirana Mart Pvt Ltd</Nm></Pty></Dbtr><DbtrAcct><Id><Othr><Id>000123456789</Id></Othr></Id></DbtrAcct>
<CdtrAcct><Id><Othr><Id>I2CVA0003</Id></Othr></Id></CdtrAcct></RltdPties>
<RltdAgts><DbtrAgt><FinInstnId><ClrSysMmbId><MmbId>HDFC0000123</MmbId></ClrSysMmbId></FinInstnId></DbtrAgt></RltdAgts>
<RmtInf><Strd><RfrdDocInf><Nb>INV-IN-1001</Nb></RfrdDocInf><RfrdDocAmt><DuePyblAmt Ccy="INR">118000.00</DuePyblAmt>
<TaxAmt><Tp><Cd>TDS194Q</Cd></Tp><Amt Ccy="INR">118.00</Amt></TaxAmt><RmtdAmt Ccy="INR">117882.00</RmtdAmt></RfrdDocAmt></Strd></RmtInf>
</TxDtls></NtryDtls></Ntry></Ntfctn></BkToCstmrDbtCdtNtfctn></Document>"#;

    #[test]
    fn camt054_with_tds() {
        let (t, r) = parse_camt(CAMT054).unwrap();
        assert_eq!(t.len(), 1);
        assert_eq!(t[0].amount_cents, 11_788_200);
        assert_eq!(t[0].rail, "NEFT");
        assert_eq!(t[0].utr.as_deref(), Some("HDFCN52026121500000001"));
        assert_eq!(t[0].counterparty_bank.as_deref(), Some("HDFC0000123"));
        assert_eq!(t[0].virtual_account.as_deref(), Some("I2CVA0003"));
        assert_eq!(r[0].bank_ref, t[0].bank_ref);
        assert_eq!(r[0].lines[0].adjustments[0].reason_code, "TDS194Q");
        assert_eq!(r[0].lines[0].adjustments[0].amount_cents, 11_800);
    }

    #[test]
    fn camt053_swift_with_charges() {
        let x = r#"<Document><BkToCstmrStmt><Stmt><Acct><Id><IBAN>GB82WEST12345698765432</IBAN></Id></Acct>
<Ntry><Amt Ccy="USD">9975.00</Amt><CdtDbtInd>CRDT</CdtDbtInd><BookgDt><Dt>2026-12-14</Dt></BookgDt>
<BkTxCd><Domn><Cd>PMNT</Cd><Fmly><Cd>RCDT</Cd><SubFmlyCd>XBCT</SubFmlyCd></Fmly></Domn></BkTxCd>
<NtryDtls><TxDtls><Refs><UETR>8a562c67-ca16-48ba-b074-65581be6f001</UETR></Refs>
<AmtDtls><TxAmt><Amt Ccy="USD">9975.00</Amt></TxAmt></AmtDtls>
<Chrgs><Rcrd><Amt Ccy="USD">25.00</Amt></Rcrd></Chrgs>
<RltdPties><Dbtr><Pty><Nm>Globex Inc</Nm></Pty></Dbtr></RltdPties>
<RltdAgts><DbtrAgt><FinInstnId><BICFI>CHASUS33</BICFI></FinInstnId></DbtrAgt></RltdAgts>
<RmtInf><Ustrd>INV-US-2001</Ustrd></RmtInf></TxDtls></NtryDtls></Ntry></Stmt></BkToCstmrStmt></Document>"#;
        let (t, _) = parse_camt(x).unwrap();
        assert_eq!(t[0].rail, "SWIFT");
        assert_eq!(t[0].charges_cents, 2500);
        assert_eq!(t[0].bank_ref, "8a562c67-ca16-48ba-b074-65581be6f001");
        assert_eq!(t[0].counterparty_bank.as_deref(), Some("CHASUS33"));
    }

    fn party(name: &str, acct: &str, bank: &str, c: &str) -> Party {
        Party { name: name.into(), account: acct.into(), bank_id: bank.into(), country: c.into(), vpa: None }
    }

    #[test]
    fn pain001_roundtrip_ids() {
        let b = PaymentBatch {
            message_id: "RUN-1".into(), created_at: "2026-12-17T09:00:00".into(), execution_date: "2026-12-18".into(),
            debtor: party("Acme Foods Pvt Ltd", "50200012345678", "HDFC0000001", "IN"),
            payments: vec![
                PaymentInstruction { end_to_end_id: "PAY-1".into(), amount_cents: 9_900_000, currency: "INR".into(),
                    creditor: party("Vendor & Sons", "000111222333", "ICIC0000456", "IN"), rail: "NEFT".into(),
                    invoice_refs: vec!["VB-1".into()], charge_bearer: None },
                PaymentInstruction { end_to_end_id: "PAY-2".into(), amount_cents: 500_000, currency: "EUR".into(),
                    creditor: party("Müller GmbH", "DE89370400440532013000", "COBADEFFXXX", "DE"), rail: "SWIFT".into(),
                    invoice_refs: vec!["RE-77".into()], charge_bearer: Some("DEBT".into()) },
            ],
        };
        let x = build_pain001(&b).unwrap();
        assert!(Document::parse(&x).is_ok());
        assert!(x.contains("<MmbId>ICIC0000456</MmbId>"));
        assert!(x.contains("<IBAN>DE89370400440532013000</IBAN>"));
        assert!(x.contains("Vendor &amp; Sons"));
        assert!(x.contains(r#"<InstdAmt Ccy="INR">99000.00</InstdAmt>"#));
        assert_eq!(x.matches("<PmtInf>").count(), 2);
    }

    #[test]
    fn pain002() {
        let x = r#"<Document><CstmrPmtStsRpt><GrpHdr><MsgId>S1</MsgId></GrpHdr>
<OrgnlGrpInfAndSts><OrgnlMsgId>RUN-1</OrgnlMsgId><GrpSts>PART</GrpSts></OrgnlGrpInfAndSts>
<OrgnlPmtInfAndSts><TxInfAndSts><OrgnlEndToEndId>PAY-1</OrgnlEndToEndId><TxSts>ACSC</TxSts><AcctSvcrRef>HDFCN5202612180001</AcctSvcrRef></TxInfAndSts>
<TxInfAndSts><OrgnlEndToEndId>PAY-2</OrgnlEndToEndId><TxSts>RJCT</TxSts><StsRsnInf><Rsn><Cd>AC01</Cd></Rsn><AddtlInf>Incorrect account number</AddtlInf></StsRsnInf></TxInfAndSts>
</OrgnlPmtInfAndSts></CstmrPmtStsRpt></Document>"#;
        let s = parse_pain002(x).unwrap();
        assert_eq!(s.original_message_id, "RUN-1");
        assert_eq!(s.payments[1].reason_code.as_deref(), Some("AC01"));
        assert_eq!(s.payments[0].bank_ref.as_deref(), Some("HDFCN5202612180001"));
    }

    #[test]
    fn pacs008_incoming() {
        let x = r#"<?xml version="1.0" encoding="UTF-8"?>
<Document xmlns="urn:iso:std:iso:20022:tech:xsd:pacs.008.001.08"><FIToFICstmrCdtTrf>
 <GrpHdr><MsgId>M1</MsgId><CreDtTm>2026-12-17T09:00:00</CreDtTm><NbOfTxs>1</NbOfTxs><SttlmInf><SttlmMtd>INDA</SttlmMtd></SttlmInf></GrpHdr>
 <CdtTrfTxInf>
  <PmtId><InstrId>I1</InstrId><EndToEndId>E2E-77</EndToEndId><TxId>T1</TxId><UETR>4f1c1d2e-8a8b-4c1f-9a77-2b9d0c1e5f10</UETR></PmtId>
  <IntrBkSttlmAmt Ccy="EUR">4985.00</IntrBkSttlmAmt><IntrBkSttlmDt>2026-12-17</IntrBkSttlmDt>
  <InstdAmt Ccy="EUR">5000.00</InstdAmt><ChrgBr>SHAR</ChrgBr>
  <ChrgsInf><Amt Ccy="EUR">15.00</Amt><Agt><FinInstnId><BICFI>DEUTDEFF</BICFI></FinInstnId></Agt></ChrgsInf>
  <Dbtr><Nm>Hansa Lebensmittel GmbH</Nm></Dbtr><DbtrAcct><Id><IBAN>DE89370400440532013000</IBAN></Id></DbtrAcct>
  <DbtrAgt><FinInstnId><BICFI>COBADEFF</BICFI></FinInstnId></DbtrAgt>
  <CdtrAgt><FinInstnId><BICFI>HDFCINBB</BICFI></FinInstnId></CdtrAgt><Cdtr><Nm>Acme Foods</Nm></Cdtr>
  <CdtrAcct><Id><Othr><Id>50200012345678</Id></Othr></Id></CdtrAcct>
  <RmtInf><Ustrd>INV-IN-1009</Ustrd></RmtInf>
 </CdtTrfTxInf></FIToFICstmrCdtTrf></Document>"#;
        let (t, _) = parse_pacs008(x).unwrap();
        assert_eq!(t.len(), 1);
        assert_eq!(t[0].amount_cents, 498_500);
        assert_eq!(t[0].charges_cents, 1_500);
        assert_eq!(t[0].bank_ref, "4f1c1d2e-8a8b-4c1f-9a77-2b9d0c1e5f10");
        assert_eq!(t[0].counterparty_bank.as_deref(), Some("COBADEFF"));
        assert_eq!(t[0].rail, "SWIFT");
        assert_eq!(t[0].account, "50200012345678");
        assert!(t[0].narrative.contains("INV-IN-1009"));
    }
}
