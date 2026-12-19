# AR and AP shadow replay

The offline runner reads one synthetic DuckDB file at a time with read-only access and external DuckDB access disabled. It calls the existing Rust matcher, credit scorecard and forecast functions through a local JSON-lines bridge. No ERP tools, PostgreSQL writes, remote model calls or messages are part of this job. The dashboards display saved results. This is a batch evaluation, not a live MCP connection or authorization to post. The generator and demo dashboard build are described in README.md.

## Reproduce from the repository root

Use the Python environment from the mixed-currency generator. Generate the mixed snapshot with `--preview` before the first replay.

```sh
analytics/.venv/bin/python analytics/warehouse.py --preview
cargo build --manifest-path rust/compute-mcp/Cargo.toml --locked --example shadow
analytics/.venv/bin/python analytics/shadow.py
analytics/.venv/bin/python analytics/test_shadow.py
```

On a Mac with standalone Command Line Tools, set `DEVELOPER_DIR=/Library/Developer/CommandLineTools` for the Cargo command if needed. Rebuild the preview web service after regenerating the demo exports. A changed FX snapshot invalidates the previous report. The web proxy checks the company and paid module for each side separately. A combined liquidity projection is shown only after both checks succeed.

## How to interpret the results

- **Payment replay.** Each bank movement is deduplicated. The opening book includes invoices issued by that date and earlier confirmed allocations. Ground truth for a day is applied after fixing that day's candidate inputs. This is a daily reset against confirmed history, so a wrong proposal never becomes tomorrow's balance. This does not test compounding errors, payment posting or concurrent allocations.
- **Candidate selection.** The synthetic feed identifies the correct counterparty. A supplied reference must exactly identify an open item. A dated FX quote must imply a unique amount in invoice minor units. Without a reference, only a unique same-currency whole-balance candidate survives. The Rust matcher receives these filtered candidates. Precision measures this combined pipeline, not the raw matcher. Cross-currency classification uses the allocation labels after prediction. The cross-currency cohort overlaps the other two cohorts.
- **Scoring.** A proposed match must get both the invoice and the applied amount right. Coverage divides proposals by all positive movements. Reversals are reviewed separately. The confidence scores are rule outputs, not calibrated probabilities. Wilson bounds are descriptive because payments from the same counterparty may be correlated. Each movement has one ground-truth invoice. The synthetic conflicting references are deliberately invalid. No blind production holdout, split remittance, currency spread or bank fee validation was performed.
- **Cash forecast.** The backtest starts on 19 September 2026 and ends on 18 December 2026. Only the opening book is included. Future invoices are excluded. The existing Rust timing model is reused for AP as an experiment. Its default settings roll past dates into the first week. Net actual movements and opening amounts use constant FX from the previous day. Weekly WAPE is total absolute error divided by total absolute actual cash. The secondary benchmark groups prior open balances by weeks relative to due date and partial-payment status across four earlier, non-overlapping 91-day windows. It was devised after inspecting the engine error. It needs a fresh holdout. Forward projections cover 19 December 2026 through 19 March 2027 and are not available cash.
- **Credit risk.** Customer balances are converted to base currency before applying the existing AR scorecard. The target is an unpaid balance 14 days after the due date of the first subsequent invoice. Cases without 14 days of follow-up are excluded. AUC measures ranking, not calibrated default probability. Orders, credit limits and deductions are absent from this dataset. Only payment behaviour is evaluated. No churn or order approval claims are supported.
- **Review queues.** Treasury and financing screens use balances and due dates only. They do not establish fundability, pricing or counterparty approval. Liquidity is an AR minus AP flow projection, excluding bank balances, new business and non-trade cash flows.

## Evidence

The summary JSON has per-company and per-module metrics, weekly projections, the two forecast histories and combined net flows. Each company directory contains match proposals with ground truth in Parquet, due-date review queues in Parquet and customer risk scores in JSON. Monetary fields use minor units. Forecasts and queue exposure use company base currency. Match principal uses invoice currency. These files contain synthetic data for all companies and are not a tenant-facing export.
