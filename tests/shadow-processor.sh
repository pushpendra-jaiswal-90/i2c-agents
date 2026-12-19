#!/bin/bash
# Isolated synthetic project only. The demo webhook is signed and loops back to its own API.
set -euo pipefail
cd "$(dirname "$0")/.."
sql() { bash scripts/shadow-preview.sh exec -T postgres psql -U i2c -d i2c -Atc "$1"; }
[[ $(sql "SELECT policy#>>'{autonomy,cash_application}' FROM tenant_policy WHERE tenant_id='acme-in'") == shadow ]]
invoice=$(sql "SELECT invoice_id FROM invoices WHERE tenant_id='acme-in' AND currency='INR' AND open_cents>0 AND invoice_id NOT IN (SELECT invoice_id FROM payment_requests) ORDER BY open_cents LIMIT 1")
[[ -n "$invoice" ]]
before=$(sql "SELECT count(*) FROM postings")
base=http://localhost:3012/api
cookie=$(mktemp)
trap 'unlink "$cookie"' EXIT
curl -fsS -c "$cookie" -X POST "$base/session?demo=1" >/dev/null
post() { curl -sS --fail-with-body -b "$cookie" -H 'Content-Type: application/json' -d "$2" "$base/t/acme-in/requests$1"; }
rid=$(post "" "{\"invoiceId\":\"$invoice\",\"by\":\"Preview\"}" | node -pe 'JSON.parse(require("fs").readFileSync(0)).requestId')
post "/$rid/simulate" '{"kind":"captured","processor":"razorpay"}'
[[ $(sql "SELECT count(*) FROM processor_payments p JOIN cases c ON c.tenant_id=p.tenant_id AND c.payment_ref=p.processor||':'||p.payment_id WHERE p.request_id='$rid' AND c.status='shadow' AND jsonb_array_length(c.controls->'controls')=7") == 1 ]]
[[ $(sql "SELECT count(*) FROM postings") == "$before" ]]
echo 'Processor shadow passed'
