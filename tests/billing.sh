# Private API in workspace.sh, using the same owner cookie across subscription changes.
billing=http://127.0.0.1:18909/api/billing
paid() {
  check "${4:-200}" -H "X-Billing-Token: $I2C_BILLING_TOKEN" -d "{\"product\":\"$1\",\"reference\":\"$2\",\"start\":\"2020-01-01T00:00:00Z\",\"end\":\"${5:-2099}-01-01T00:00:00Z\"}" "$billing/$3"
}
access() { check "$1" -b "$tmp/session" "$base/t/one/$2"; }
modules_ui() {
  if [[ -n "${I2C_TEST_CHROME:-}" ]]; then I2C_EXPECT="$1" node tests/modules.cjs; fi
}
check 403 -H "Authorization: Bearer $I2C_KEY" -d '{}' "$billing/settled"
check 404 -b "$tmp/session" -d '{}' "$base/billing/settled"
paid ap initial refunded
paid ap initial settled
paid ar expired settled 200 2021
access 403 runs
access 403 collections
modules_ui none
paid ar one settled
paid ar one settled
paid ar one settled 409 2098
access 200 collections
access 403 bills
access 403 market/assets?kind=refinance
access 200 summary
grep -q '"paymentRuns":\[\]' "$tmp/body"
check 403 -b "$tmp/session" -d '{"kind":"vendors","csv":""}' "$base/t/one/import"
modules_ui ar
paid ar one refunded
paid ap second settled
access 200 bills
access 403 voice
access 403 collections
access 403 practice/today
access 403 market/assets?kind=ar
access 200 market/assets?kind=ap
check 403 -b "$tmp/session" -d '{"kind":"ar","ref":"inv","balance":100}' "$base/t/one/market"
modules_ui ap
paid ar renewal settled
access 200 collections
access 200 runs
echo "Paid module tests passed"
