//! Invoice arithmetic, deterministic and in paise: line values, discounts, GST split
//! (CGST+SGST within a state, IGST across states), round-off, and the GST e-invoice JSON
//! (IRP schema 1.1) that is sent to the Invoice Registration Portal for an IRN.
//! Outside India the same lines get one VAT/sales-tax amount and no e-invoice.
use crate::money::{exponent, format_minor, inr_in_words, parse_minor};
use schemars::JsonSchema;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema)]
pub struct Address {
    pub legal_name: String,
    #[serde(default)] pub gstin: Option<String>,
    #[serde(default)] pub line1: String,
    #[serde(default)] pub city: String,
    #[serde(default)] pub pin: String,
    /// GST state code ("27" Maharashtra, "29" Karnataka). Defaults to the GSTIN's first two digits.
    #[serde(default)] pub state_code: Option<String>,
    #[serde(default = "d_in")] pub country: String,
}
fn d_in() -> String { "IN".into() }

impl Address {
    pub fn state(&self) -> Option<String> {
        self.state_code.clone().or_else(|| self.gstin.as_ref().filter(|g| g.len() >= 2).map(|g| g[..2].to_string()))
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema)]
pub struct LineInput {
    pub description: String,
    /// HSN (goods) or SAC (services) code.
    #[serde(default)] pub hsn: String,
    /// Decimal quantity, up to 3 places ("12", "2.5").
    pub quantity: String,
    #[serde(default = "d_unit")] pub unit: String,
    pub unit_price_cents: i64,
    #[serde(default)] pub discount_cents: i64,
    /// Tax rate in basis points: 1800 = 18%.
    pub tax_rate_bps: i64,
    #[serde(default)] pub is_service: bool,
}
fn d_unit() -> String { "NOS".into() }

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema)]
pub struct InvoiceInput {
    pub invoice_no: String,
    /// YYYY-MM-DD
    pub invoice_date: String,
    #[serde(default)] pub due_date: Option<String>,
    pub currency: String,
    pub seller: Address,
    pub buyer: Address,
    /// Place of supply state code; defaults to the buyer's state.
    #[serde(default)] pub place_of_supply: Option<String>,
    pub lines: Vec<LineInput>,
    /// Round the total to the nearest rupee (common on Indian invoices).
    #[serde(default)] pub round_off: bool,
    /// INV, CRN (credit note) or DBN (debit note).
    #[serde(default = "d_typ")] pub doc_type: String,
    /// UPI VPA to print as a pay-by-QR code.
    #[serde(default)] pub upi_vpa: Option<String>,
}
fn d_typ() -> String { "INV".into() }

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema)]
pub struct LineOut {
    pub sl_no: usize,
    pub description: String,
    pub hsn: String,
    pub quantity: String,
    pub unit: String,
    pub unit_price_cents: i64,
    pub gross_cents: i64,
    pub discount_cents: i64,
    pub taxable_cents: i64,
    pub tax_rate_bps: i64,
    pub cgst_cents: i64,
    pub sgst_cents: i64,
    pub igst_cents: i64,
    pub tax_cents: i64,
    pub total_cents: i64,
    pub is_service: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, JsonSchema)]
pub struct InvoiceComputed {
    pub input: InvoiceInput,
    pub lines: Vec<LineOut>,
    /// intra_state (CGST+SGST) | inter_state (IGST) | export | non_gst
    pub tax_regime: String,
    pub taxable_cents: i64,
    pub cgst_cents: i64,
    pub sgst_cents: i64,
    pub igst_cents: i64,
    pub tax_cents: i64,
    pub round_off_cents: i64,
    pub total_cents: i64,
    pub amount_in_words: String,
    pub upi_uri: Option<String>,
    /// GST e-invoice payload (IRP schema 1.1), for Indian B2B invoices.
    pub e_invoice: Option<Value>,
}

fn round_div(n: i128, d: i128) -> i64 {
    // half away from zero
    let q = (n.abs() + d / 2) / d;
    (if n < 0 { -q } else { q }) as i64
}

fn parse_qty_milli(q: &str) -> Result<i64, String> { parse_minor(q, 3) }

fn gstin_ok(g: &str) -> bool {
    let b = g.as_bytes();
    b.len() == 15 && b[..2].iter().all(u8::is_ascii_digit) && b[2..7].iter().all(u8::is_ascii_alphabetic)
        && b[7..11].iter().all(u8::is_ascii_digit) && b[11].is_ascii_alphabetic() && b[13] == b'Z'
}

pub fn compute(inv: &InvoiceInput) -> Result<InvoiceComputed, String> {
    if inv.lines.is_empty() { return Err("no_lines".into()); }
    let india = inv.seller.country == "IN";
    if india {
        if let Some(g) = &inv.seller.gstin { if !gstin_ok(g) { return Err(format!("invalid_gstin: seller {g}")); } }
        if let Some(g) = &inv.buyer.gstin { if !gstin_ok(g) { return Err(format!("invalid_gstin: buyer {g}")); } }
    }
    let pos = inv.place_of_supply.clone().or_else(|| inv.buyer.state());
    let regime = if !india { "non_gst" } else if inv.buyer.country != "IN" { "export" }
        else if inv.seller.state().is_some() && inv.seller.state() == pos { "intra_state" } else { "inter_state" };
    let mut lines = vec![];
    for (i, l) in inv.lines.iter().enumerate() {
        let q = parse_qty_milli(&l.quantity)?;
        if q <= 0 || l.unit_price_cents < 0 || l.discount_cents < 0 || l.tax_rate_bps < 0 {
            return Err(format!("invalid_line {}: quantity, price, discount and rate must be positive", i + 1));
        }
        let gross = round_div(q as i128 * l.unit_price_cents as i128, 1000);
        if l.discount_cents > gross { return Err(format!("invalid_line {}: discount exceeds line value", i + 1)); }
        let taxable = gross - l.discount_cents;
        let rate = if regime == "export" { 0 } else { l.tax_rate_bps };
        let (cgst, sgst, igst) = match regime {
            "intra_state" => { let half = round_div(taxable as i128 * rate as i128, 20_000); (half, half, 0) }
            "inter_state" | "non_gst" => (0, 0, round_div(taxable as i128 * rate as i128, 10_000)),
            _ => (0, 0, 0),
        };
        let tax = cgst + sgst + igst;
        lines.push(LineOut { sl_no: i + 1, description: l.description.clone(), hsn: l.hsn.clone(), quantity: l.quantity.clone(),
            unit: l.unit.clone(), unit_price_cents: l.unit_price_cents, gross_cents: gross, discount_cents: l.discount_cents,
            taxable_cents: taxable, tax_rate_bps: rate, cgst_cents: cgst, sgst_cents: sgst, igst_cents: igst, tax_cents: tax,
            total_cents: taxable + tax, is_service: l.is_service });
    }
    let sum = |f: fn(&LineOut) -> i64| lines.iter().map(f).sum::<i64>();
    let (taxable, cgst, sgst, igst) = (sum(|l| l.taxable_cents), sum(|l| l.cgst_cents), sum(|l| l.sgst_cents), sum(|l| l.igst_cents));
    let tax = cgst + sgst + igst;
    let raw = taxable + tax;
    let unit = 10_i64.pow(exponent(&inv.currency));
    let total = if inv.round_off { round_div(raw as i128, unit as i128) * unit } else { raw };
    let upi_uri = match (&inv.upi_vpa, inv.currency.as_str()) {
        (Some(vpa), "INR") => Some(crate::upi::intent_uri(vpa, &inv.seller.legal_name, total, &inv.invoice_no, &format!("Invoice {}", inv.invoice_no))?),
        _ => None,
    };
    let mut out = InvoiceComputed {
        input: inv.clone(), lines, tax_regime: regime.into(), taxable_cents: taxable, cgst_cents: cgst, sgst_cents: sgst,
        igst_cents: igst, tax_cents: tax, round_off_cents: total - raw, total_cents: total,
        amount_in_words: if inv.currency == "INR" { inr_in_words(total) } else { format!("{} {}", inv.currency, format_minor(total, exponent(&inv.currency))) },
        upi_uri, e_invoice: None,
    };
    if india && inv.buyer.gstin.is_some() && inv.seller.gstin.is_some() {
        out.e_invoice = Some(e_invoice(&out, pos.unwrap_or_default()));
    }
    Ok(out)
}

fn rupees(c: i64) -> Value {
    // IRP wants JSON numbers with two decimals; serialize via a decimal string to stay exact.
    serde_json::from_str(&format_minor(c, 2)).unwrap()
}

fn e_invoice(c: &InvoiceComputed, pos: String) -> Value {
    let i = &c.input;
    let d = &i.invoice_date;
    let dt = if d.len() == 10 { format!("{}/{}/{}", &d[8..10], &d[5..7], &d[0..4]) } else { d.clone() };
    let party = |a: &Address, buyer: bool| {
        let mut v = json!({"Gstin": a.gstin, "LglNm": a.legal_name, "Addr1": a.line1, "Loc": a.city,
            "Pin": a.pin.parse::<u32>().unwrap_or(0), "Stcd": a.state().unwrap_or_default()});
        if buyer { v["Pos"] = json!(pos); }
        v
    };
    json!({
        "Version": "1.1",
        "TranDtls": {"TaxSch": "GST", "SupTyp": if c.tax_regime == "export" { "EXPWOP" } else { "B2B" }},
        "DocDtls": {"Typ": i.doc_type, "No": i.invoice_no, "Dt": dt},
        "SellerDtls": party(&i.seller, false),
        "BuyerDtls": party(&i.buyer, true),
        "ItemList": c.lines.iter().map(|l| json!({
            "SlNo": l.sl_no.to_string(), "PrdDesc": l.description, "IsServc": if l.is_service { "Y" } else { "N" },
            "HsnCd": l.hsn, "Qty": serde_json::from_str::<Value>(&format_minor(parse_minor(&l.quantity, 3).unwrap_or(0), 3)).unwrap(),
            "Unit": l.unit, "UnitPrice": rupees(l.unit_price_cents), "TotAmt": rupees(l.gross_cents), "Discount": rupees(l.discount_cents),
            "AssAmt": rupees(l.taxable_cents), "GstRt": serde_json::from_str::<Value>(&format_minor(l.tax_rate_bps, 2)).unwrap(),
            "IgstAmt": rupees(l.igst_cents), "CgstAmt": rupees(l.cgst_cents), "SgstAmt": rupees(l.sgst_cents), "TotItemVal": rupees(l.total_cents),
        })).collect::<Vec<_>>(),
        "ValDtls": {"AssVal": rupees(c.taxable_cents), "CgstVal": rupees(c.cgst_cents), "SgstVal": rupees(c.sgst_cents),
            "IgstVal": rupees(c.igst_cents), "RndOffAmt": rupees(c.round_off_cents), "TotInvVal": rupees(c.total_cents)},
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    pub fn sample(buyer_gstin: &str) -> InvoiceInput {
        serde_json::from_value(json!({
            "invoice_no": "INV-IN-1001", "invoice_date": "2026-12-01", "currency": "INR", "round_off": true,
            "upi_vpa": "acmefoods@hdfcbank",
            "seller": {"legal_name": "Acme Foods Pvt Ltd", "gstin": "27AAACA1234F1Z5", "line1": "Plot 7, MIDC", "city": "Pune", "pin": "411019"},
            "buyer": {"legal_name": "Kirana Mart Pvt Ltd", "gstin": buyer_gstin, "line1": "12 MG Road", "city": "City", "pin": "560001"},
            "lines": [
                {"description": "Masala oats 500g", "hsn": "19041020", "quantity": "1000", "unit": "PCS", "unit_price_cents": 8500, "tax_rate_bps": 1800},
                {"description": "Green tea 100 bags", "hsn": "09021090", "quantity": "200", "unit": "BOX", "unit_price_cents": 6250, "discount_cents": 50000, "tax_rate_bps": 500}
            ]
        })).unwrap()
    }
    #[test]
    fn intra_state() {
        let c = compute(&sample("27AABCK1234M1Z2")).unwrap();
        assert_eq!(c.tax_regime, "intra_state");
        assert_eq!(c.lines[0].taxable_cents, 8_500_000);
        assert_eq!(c.lines[0].cgst_cents, 765_000);
        assert_eq!(c.lines[1].taxable_cents, 1_200_000);
        assert_eq!(c.lines[1].sgst_cents, 30_000);
        assert_eq!(c.total_cents, 8_500_000 + 1_530_000 + 1_200_000 + 60_000);
        let e = c.e_invoice.unwrap();
        assert_eq!(e["ValDtls"]["TotInvVal"], json!(112900.00));
        assert_eq!(e["DocDtls"]["Dt"], "01/12/2026");
        assert!(c.upi_uri.unwrap().contains("am=112900.00"));
    }
    #[test]
    fn inter_state_and_round_off() {
        let mut s = sample("29AABCK1234M1Z2");
        s.lines[0].unit_price_cents = 8533; // 85,330.00 taxable; 18% IGST = 15,359.40
        let c = compute(&s).unwrap();
        assert_eq!(c.tax_regime, "inter_state");
        assert_eq!(c.igst_cents, 1_535_940 + 60_000);
        assert_eq!(c.total_cents % 100, 0);
        assert_eq!(c.total_cents - c.round_off_cents, c.taxable_cents + c.tax_cents);
    }
    #[test]
    fn rejects_bad_gstin() {
        assert!(compute(&sample("XX")).is_err());
    }
}
