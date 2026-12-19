# Local AR and AP warehouse

Open `data/warehouse/mixed/dashboard.html` offline. The company selector switches between five synthetic tenants. Each firm has its own DuckDB database and Parquet exports. The combined dashboard and ZIP are for synthetic testing only.

## Reproduce the run

Run these commands from the project root using Python 3.12 and uv. The generator replaces synthetic tables and exports in its own directory. It has no path to the app database.

```sh
uv venv --python 3.12 analytics/.venv
uv pip install --python analytics/.venv/bin/python -r analytics/requirements.txt
analytics/.venv/bin/python analytics/warehouse.py --seed 421 --invoices 30000
```

The snapshot date is 18 December 2026. The default run generates 20,000 AR invoices and 10,000 AP bills per firm. A customer or supplier can pay late, settle in instalments, reverse a payment or leave a balance. Each movement applies to one invoice. A positive amount means cash received for AR or paid for AP. Reversals carry a negative amount. Amounts are in paise or cents. Keep currency and side separate.

## Currency reporting

Every company has INR, USD, EUR, GBP and AED on both sides. The reporting default is USD for acme-us and INR for the other four tenants. Use the Original selector to filter document currency and the Reporting selector to change valuation. The DuckDB snapshot is independent of operational records.

The snapshot contains 715 days of synthetic cross rates. The paths are illustrative and unsuitable for live postings. The rate is reporting units per original unit, stored as integer millionths. The USD and AED paths have a fixed ratio. A conversion rounds to the nearest minor unit, with ties rounded away from zero.

- `payments.cash_minor` is the amount applied in invoice currency. The bank leg uses `settlement_currency` and `settlement_minor`. Some foreign invoices settle in the company base currency. A reversal undoes the original bank leg at its original rate.
- `fx_items.booked` is face value at issue. `net_cash` uses each bank leg's settlement rate. `open_reporting` revalues the unpaid amount at the snapshot date.
- For AR, realized FX equals net cash less the settled portion at book value. The settled portion is booked value minus the remaining principal at the issue rate. Unrealized FX is the difference between closing and issue value of the remaining principal. AP reverses both signs. A positive value indicates a gain. Rounding on cross-currency settlements can contribute small differences.
- `fx_items` and `fx_portfolio` have five reporting alternatives. Always filter to one reporting currency before aggregating. Sum original amounts only within one original currency. The snapshot totals sum rounded document values.
- For a demo web build in the application repository, add `--preview` to the generation command and rebuild the web app. This writes only synthetic aggregates and example rows to `web/lib/demo-fx.json`. Web access requires the local demo, company membership and the relevant module. The separate Ledger screen uses synthetic closing quotes for indicative totals and row conversions. It never posts FX to PostgreSQL.

## Explore a firm

```sh
analytics/.venv/bin/python - <<'PY'
import duckdb
with duckdb.connect('data/warehouse/mixed/acme-in/finance.duckdb', read_only=True) as db:
    db.sql("""SELECT side,currency,reporting,open_minor,open_reporting,realized,unrealized
              FROM fx_portfolio WHERE reporting='INR' ORDER BY side,currency""").show()
    db.sql("""SELECT party_id, currency, overdue / 100 AS overdue_amount,
                     missed_due, matured
              FROM party_history WHERE side='AR' AND matured >= 10
              AND currency='INR' ORDER BY overdue DESC LIMIT 10""").show()
    db.sql("""SELECT invoice_id, due_date, paid_minor, open_minor, movements
              FROM open_items WHERE payment_state='Partial' AND side='AP'
              ORDER BY due_date LIMIT 10""").show()
PY
```

## What was checked

The generator tracks expected totals independently as it emits events. DuckDB deduplicates by tenant and payment ID and rebuilds balances. FakeSnow runs the source Snowflake SQL through a patched local connector. SQLGlot translates the same SQL into Databricks SQL, then back to DuckDB for local execution. The script compares native and FX portfolio totals, aging, evidence and party history for all three paths. It also checks event counts and nonnegative balances. These checks do not validate a cloud runtime, access policies, cost or performance.

The input tables are invoices, parties, bank_feed, allocations and fx_rates. Allocations are synthetic ground truth. Exclude them and derived balances from candidate generation when evaluating a matcher. The evidence view examines only the payment reference, party, side, currency and face value. A part amount can be the final instalment. A missing reference is not automatically a failed match. Party history describes past outcomes and is not a credit score.

## Connecting a customer later

1. Choose the customer's existing Snowflake or Databricks environment when available. Use a read-only identity limited to that company's approved views. Keep operational writes in PostgreSQL.
2. Map invoice, party, payment and allocation identifiers to the input contract. Include currency, value date, change timestamp and a stable event ID. Keep documents in the source store and transfer references only.
3. Extract a per-company snapshot, then process incremental changes with a replay window for corrections. Preserve refunds and reversals. A consolidated payment needs allocation amounts per invoice before using these example views.
4. Reconcile totals per company, currency and side against the source ledger. Quarantine unexplained differences. Advance the extraction watermark only after reconciliation.
5. Publish authorized aggregates to AR and AP. Validate the generated SQL in the target warehouse and test tenant separation before using real records. The local selector is a demonstration control and provides no access enforcement.
