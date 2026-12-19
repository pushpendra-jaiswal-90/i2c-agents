//! Offline bridge to the same pure computations used by the scoring MCP service.
//! One JSON request per line. No transport, ERP credentials or posting tools.
#![allow(dead_code)]
#[path="../src/edi820.rs"] mod edi820;
#[path="../src/money.rs"] mod money;
#[path="../src/forecast.rs"] mod forecast;
#[path="../src/matcher.rs"] mod matcher;
#[path="../src/risk.rs"] mod risk;

use std::io::{self, BufRead};
use serde::Deserialize;
use serde_json::json;

#[derive(Deserialize)]
struct Receipt {
    amount: i64,
    currency: String,
    narrative: String,
    open: Vec<matcher::OpenItem>,
}

#[derive(Deserialize)]
#[serde(rename_all="snake_case")]
enum Request {
    Match(Vec<Receipt>),
    Risk(Vec<risk::CustomerFeatures>),
    Forecast(forecast::ForecastRequest),
}

fn main() -> anyhow::Result<()> {
    for line in io::stdin().lock().lines() {
        let output = match serde_json::from_str::<Request>(&line?)? {
            Request::Match(rows) => json!(rows.into_iter().map(|r| {
                let ctx = matcher::PaymentContext {
                    currency: Some(r.currency),
                    narrative: r.narrative,
                    ..Default::default()
                };
                let m = matcher::match_payment_ctx(r.amount, &[], &r.open, &ctx);
                json!({"apps": m.applications.iter().map(|a| (&a.invoice_id,a.applied_cents)).collect::<Vec<_>>(),
                       "confidence":m.confidence,"held":m.unapplied_cents,"deductions":m.deduction_total_cents})
            }).collect::<Vec<_>>()),
            Request::Risk(rows) => json!(rows.iter().map(risk::health).collect::<Vec<_>>()),
            Request::Forecast(req) => {
                let f = forecast::forecast(&req).map_err(anyhow::Error::msg)?;
                json!(f.weeks)
            }
        };
        println!("{output}");
    }
    Ok(())
}
