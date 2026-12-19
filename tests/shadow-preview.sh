#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
sql() { bash scripts/shadow-preview.sh exec -T postgres psql -U i2c -d i2c -Atc "$1"; }
snapshot() {
  sql "SELECT (SELECT count(*) FROM postings),(SELECT count(*) FROM applications),md5(string_agg(invoice_id||':'||open_cents,',' ORDER BY invoice_id)) FROM invoices"
}
before=$(snapshot)
for company in acme-in acme-us; do
  [[ $(sql "SELECT policy#>>'{autonomy,cash_application}' FROM tenant_policy WHERE tenant_id='$company'") == shadow ]]
  bash scripts/shadow-preview.sh exec -T api java -jar agents.jar cash run --tenant "$company"
  [[ $(sql "SELECT count(*) FROM cases WHERE tenant_id='$company' AND status='shadow' AND jsonb_array_length(controls->'controls')=7") -gt 0 ]]
  [[ $(snapshot) == "$before" ]]
  bash scripts/shadow-preview.sh exec -T api java -jar agents.jar shadow-evaluate --tenant "$company" --gold gold.json
done
[[ $(snapshot) == "$before" ]]
sql "SELECT tenant_id,status,count(*) FROM cases GROUP BY 1,2 ORDER BY 1,2"
echo "Shadow replay passed. Ledger snapshot unchanged."
