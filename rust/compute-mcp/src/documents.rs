//! Per-tenant document templates: invoices and credit notes for AR, payment advices for AP.
//! Templates are Jinja (minijinja), stored per tenant and versioned by the erp servers; this module
//! only checks and renders them. Numbers are computed before rendering, so a template can change
//! the look but never the arithmetic.
use crate::money::{exponent, format_grouped, format_inr, format_minor};
use minijinja::{Environment, Value as JValue};
use serde_json::{Value, json};

pub const DEFAULT_INVOICE: &str = include_str!("../templates/invoice.html.j2");
pub const DEFAULT_PAYMENT_ADVICE: &str = include_str!("../templates/payment_advice.html.j2");

pub fn default_template(doc_type: &str) -> Option<&'static str> {
    match doc_type {
        "invoice" | "credit_note" | "debit_note" => Some(DEFAULT_INVOICE),
        "payment_advice" => Some(DEFAULT_PAYMENT_ADVICE),
        _ => None,
    }
}

fn env() -> Environment<'static> {
    let mut e = Environment::new();
    e.set_auto_escape_callback(|_| minijinja::AutoEscape::Html);
    e.set_undefined_behavior(minijinja::UndefinedBehavior::Strict);
    // {{ amount_cents | money("INR") }} -> "1,18,000.00" (lakh/crore grouping); other currencies -> "1,234.50"
    e.add_filter("money", |v: i64, ccy: Option<String>| -> String {
        let c = ccy.unwrap_or_else(|| "INR".into());
        if c == "INR" { format_inr(v) } else { format_grouped(v, exponent(&c)) }
    });
    e.add_filter("pct", |bps: i64| -> String { format_minor(bps, 2).trim_end_matches('0').trim_end_matches('.').to_string() });
    e.add_filter("qr", |data: String| -> Result<JValue, minijinja::Error> {
        crate::upi::qr_svg(&data).map(JValue::from_safe_string).map_err(|e| minijinja::Error::new(minijinja::ErrorKind::InvalidOperation, e))
    });
    e
}

/// Build the template context. Invoices are computed first (GST, totals, UPI link).
pub fn context(doc_type: &str, data: &Value) -> Result<Value, String> {
    match doc_type {
        "invoice" | "credit_note" | "debit_note" => {
            let input: crate::gst::InvoiceInput = serde_json::from_value(data.get("invoice").cloned().unwrap_or(data.clone()))
                .map_err(|e| format!("invalid_invoice: {e}"))?;
            let c = crate::gst::compute(&input)?;
            Ok(json!({"doc_type": doc_type, "doc": c, "tenant": data.get("tenant").cloned().unwrap_or(json!({}))}))
        }
        "payment_advice" => {
            for k in ["tenant", "vendor", "payment", "lines"] {
                if data.get(k).is_none() { return Err(format!("invalid_payment_advice: missing {k}")); }
            }
            let lines = data["lines"].as_array().ok_or("invalid_payment_advice: lines must be a list")?;
            let paid: i64 = lines.iter().map(|l| l["paid_cents"].as_i64().unwrap_or(0)).sum();
            let amount = data["payment"]["amount_cents"].as_i64().ok_or("invalid_payment_advice: payment.amount_cents")?;
            if paid != amount {
                return Err(format!("amount_mismatch: lines pay {paid} but the payment is {amount}"));
            }
            let mut v = data.clone();
            v["doc_type"] = json!(doc_type);
            Ok(v)
        }
        other => Err(format!("unknown_doc_type: {other} (invoice, credit_note, debit_note, payment_advice)")),
    }
}

pub fn render(template: &str, doc_type: &str, data: &Value) -> Result<String, String> {
    let ctx = context(doc_type, data)?;
    let mut e = env();
    e.add_template_owned("t".to_string(), template.to_string()).map_err(|e| format!("template_syntax: {e}"))?;
    e.get_template("t").unwrap().render(JValue::from_serialize(&ctx)).map_err(|e| format!("template_render: {e:#}"))
}

/// Check a tenant's template before it is activated: it must parse and render the sample document.
pub fn check(template: &str, doc_type: &str) -> Result<usize, String> {
    let html = render(template, doc_type, &sample(doc_type).ok_or(format!("unknown_doc_type: {doc_type}"))?)?;
    Ok(html.len())
}

pub fn sample(doc_type: &str) -> Option<Value> {
    let tenant = json!({"name": "Acme Foods Pvt Ltd", "logo_url": "", "bank": {"name": "HDFC Bank", "account": "50200012345678", "ifsc": "HDFC0000001"},
        "terms": "Payment due in 30 days.", "brand_color": "#1f4e79"});
    match doc_type {
        "invoice" | "credit_note" | "debit_note" => Some(json!({"tenant": tenant, "invoice": {
            "invoice_no": "INV-SAMPLE-1", "invoice_date": "2026-12-01", "due_date": "2026-12-31", "currency": "INR", "round_off": true,
            "doc_type": match doc_type { "credit_note" => "CRN", "debit_note" => "DBN", _ => "INV" },
            "upi_vpa": "acmefoods@hdfcbank",
            "seller": {"legal_name": "Acme Foods Pvt Ltd", "gstin": "27AAACA1234F1Z5", "line1": "Plot 7, MIDC", "city": "Pune", "pin": "411019"},
            "buyer": {"legal_name": "Kirana Mart Pvt Ltd", "gstin": "29AABCK1234M1Z2", "line1": "12 MG Road", "city": "Bengaluru", "pin": "560001"},
            "lines": [{"description": "Masala oats 500g", "hsn": "19041020", "quantity": "10", "unit": "PCS", "unit_price_cents": 8500, "tax_rate_bps": 1800}]}})),
        "payment_advice" => Some(json!({"tenant": tenant,
            "vendor": {"name": "Sunrise Packaging", "account": "000111222333", "ifsc": "ICIC0000456"},
            "payment": {"end_to_end_id": "PAY-SAMPLE-1", "utr": "ICICN52026121800000001", "date": "2026-12-18", "rail": "NEFT", "currency": "INR", "amount_cents": 98_000_000},
            "lines": [{"bill_no": "SP/26/881", "bill_date": "2026-11-20", "gross_cents": 100_000_000, "tds_cents": 1_000_000, "tds_section": "194C", "other_deductions_cents": 1_000_000, "paid_cents": 98_000_000}]})),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn defaults_render() {
        for t in ["invoice", "credit_note", "payment_advice"] {
            let html = render(default_template(t).unwrap(), t, &sample(t).unwrap()).unwrap();
            assert!(html.contains("Acme Foods"), "{t}");
        }
        let html = render(DEFAULT_INVOICE, "invoice", &sample("invoice").unwrap()).unwrap();
        assert!(html.contains("<svg"));          // UPI QR
        assert!(html.contains("1,003.00"));      // 850 + 18% IGST = 1003.00
        assert!(html.contains("IGST"));
    }
    #[test]
    fn tenant_template_and_escaping() {
        let t = "<h1>{{ tenant.name }}</h1><p>{{ doc.input.invoice_no }} {{ doc.total_cents | money('INR') }}</p>";
        let mut d = sample("invoice").unwrap();
        d["tenant"]["name"] = json!("<script>x</script>");
        let html = render(t, "invoice", &d).unwrap();
        assert!(html.contains("&lt;script&gt;"));
        assert!(html.contains("INV-SAMPLE-1 1,003.00"));
    }
    #[test]
    fn bad_templates_are_rejected() {
        assert!(check("{% for x in %}", "invoice").unwrap_err().starts_with("template_syntax"));
        assert!(check("{{ doc.no_such_field }}", "invoice").unwrap_err().starts_with("template_render"));
    }
    #[test]
    fn payment_advice_must_tie_out() {
        let mut d = sample("payment_advice").unwrap();
        d["payment"]["amount_cents"] = json!(1);
        assert!(render(DEFAULT_PAYMENT_ADVICE, "payment_advice", &d).unwrap_err().starts_with("amount_mismatch"));
    }
}
