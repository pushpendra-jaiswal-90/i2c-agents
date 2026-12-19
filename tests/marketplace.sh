# Sourced by workspace.sh inside its disposable database and authenticated CA session.
sql <<'SQL'
INSERT INTO customers(customer_id,tenant_id,name) VALUES ('customer','one','Private Customer');
INSERT INTO invoices(invoice_id,tenant_id,customer_id,currency,amount_cents,taxable_cents,open_cents,invoice_date,due_date)
VALUES ('inv','one','customer','INR',10000,10000,10000,current_date,current_date+30);
INSERT INTO vendors(vendor_id,tenant_id,name,country,currency) VALUES ('v','one','Private Vendor','IN','INR');
INSERT INTO bills(bill_id,tenant_id,vendor_id,vendor_bill_no,bill_date,due_date,currency,gross_cents,taxable_cents,open_cents)
VALUES ('bill','one','v','12',current_date,current_date+30,'INR',10000,10000,10000),
       ('past','one','v','13',current_date-20,current_date-1,'INR',10000,10000,10000);
SQL
market="$base/t/one/market"
owner() { local code=$1; shift; check "$code" -b "$tmp/session" "$@"; }
id_from_body() { node -p "JSON.parse(require('fs').readFileSync(process.argv[1])).id" "$tmp/body"; }
today=$(sql -Atc 'SELECT current_date')
later=$(sql -Atc 'SELECT current_date+60')
owner 200 "$market/assets?kind=ar"
grep -q 'Private Customer' "$tmp/body"
owner 200 -d '{"kind":"ar","ref":"inv","balance":10000}' "$market"
listing=$(id_from_body)
owner 409 -d '{"kind":"ar","ref":"inv","balance":10000}' "$market"
owner 404 -d '{"funder":"Wrong"}' "$base/t/two/market/$listing/invite"
invite() {
  owner 200 -d '{"funder":"Test lender"}' "$market/$1/invite"
  token=$(id_from_body)
  auth="Authorization: Bearer $token"
  check 200 -H "$auth" "$base/quote"
  if grep -qE 'Private|Test lender|tenant|invoiceId' "$tmp/body"; then exit 1; fi
  check 401 -H "$auth" "$base/tenants"
}
invite "$listing"
sql -c "UPDATE market_offers SET expires=now()-interval '1 minute'"
check 404 -H "$auth" "$base/quote"
invite "$listing"
quote="{\"amount\":9700,\"validThrough\":\"$today\",\"repayment\":\"\"}"
check 200 -H "$auth" -d "$quote" "$base/quote"
offer=$(id_from_body)
check 404 -H "$auth" -d "$quote" "$base/quote"
owner 200 "$market"
grep -q '9700' "$tmp/body"
sql -c "UPDATE invoices SET open_cents=9900 WHERE invoice_id='inv'"
owner 409 -X POST "$market/$listing/select/$offer"
owner 200 -X POST "$market/$listing/withdraw"
owner 200 -d '{"kind":"ap","ref":"bill","balance":10000}' "$market"
listing=$(id_from_body)
owner 409 -d '{"kind":"refinance","ref":"bill","balance":10000}' "$market"
owner 409 -X POST "$market/$listing/select/$offer"
invite "$listing"
check 200 -H "$auth" -d "$quote" "$base/quote"
offer=$(id_from_body)
owner 200 -X POST "$market/$listing/select/$offer"
owner 404 -X POST "$market/$listing/select/$offer"
owner 409 -d '{"kind":"ap","ref":"past","balance":10000}' "$market"
owner 200 -d '{"kind":"refinance","ref":"past","balance":10000}' "$market"
listing=$(id_from_body)
invite "$listing"
check 400 -H "$auth" -d "$quote" "$base/quote"
check 200 -H "$auth" -d "{\"amount\":10100,\"validThrough\":\"$today\",\"repayment\":\"$later\"}" "$base/quote"
owner 200 -X POST "$market/$listing/select/$(id_from_body)"
test "$(sql -Atc 'SELECT sum(open_cents) FROM bills')" = 20000
owner 200 -d '{"provider":"Example","category":"CA","contact":"ca@example.test","pricing":"Hourly"}' "$market/services"
service=$(id_from_body)
owner 200 -X POST "$market/services/$service/save"
owner 200 "$market/services"
grep -q '"shortlisted":true' "$tmp/body"
owner 200 "$base/t/two/market/services"
test "$(cat "$tmp/body")" = '[]'
echo "Marketplace smoke test passed"
