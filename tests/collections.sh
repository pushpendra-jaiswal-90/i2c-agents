# Runs after marketplace.sh using its disposable invoice. No live email credentials.
queue="$base/t/one/collections"
owner 200 "$queue"
grep -q '"invoice":"inv"' "$tmp/body"
owner 404 -d '{"customer":"customer","contact":"AP","phone":"","email":"ap@example.test","whatsappOk":false}' "$base/t/two/collections/contact"
owner 400 -d '{"invoice":"inv","channel":"voice","balance":9900}' "$queue/prepare"
owner 200 -d '{"customer":"customer","contact":"AP","phone":"+919876543210","email":"ap@example.test","whatsappOk":true}' "$queue/contact"
owner 409 -d '{"invoice":"inv","channel":"email","balance":10000}' "$queue/prepare"
if [[ -n "${I2C_TEST_CHROME:-}" ]]; then node tests/modules.cjs; fi
age_contacts() {
  sql -c "UPDATE ar_reminders SET created=created-interval '2 days',sent_at=sent_at-interval '2 days',responded=responded-interval '2 days' WHERE invoice_id='inv'"
}
paused() {
  owner 409 -d '{"invoice":"inv","channel":"email","balance":9900}' "$queue/prepare"
}
review_contact() {
  age_contacts
  paused
  owner 200 -d "{\"invoice\":\"inv\",\"balance\":9900,\"count\":$1,\"reason\":\"Checked with AP and reconciled\"}" "$queue/review"
}
owner 409 -d '{"invoice":"inv","channel":"email","balance":9900,"level":5}' "$queue/prepare"
prepare_reminder() {
  owner 200 -d "{\"invoice\":\"inv\",\"channel\":\"$1\",\"balance\":9900}" "$queue/prepare"
  rid=$(id_from_body)
  reply_key=$(node -p "JSON.parse(require('fs').readFileSync(process.argv[1])).key" "$tmp/body")
  reply_header="Authorization: Bearer $reply_key"
  payload="{\"id\":\"$rid\",\"key\":\"$reply_key\",\"message\":\"Test\",\"email\":\"ap@example.test\"}"
}
prepare_reminder email
owner 400 -d "$payload" "$queue/email"
owner 404 -d "$payload" "$base/t/two/collections/confirm"
owner 200 -d "$payload" "$queue/confirm"
owner 409 -d "$payload" "$queue/confirm"
check 401 -H "$reply_header" "$queue"
check 200 -H "$reply_header" "$base/reply"
if grep -qE 'customer|@|phone|credit|Private Customer' "$tmp/body"; then exit 1; fi
check 400 -H "$reply_header" -d '{"status":"promise","promised":"2020-01-01","note":""}' "$base/reply"
check 200 -H "$reply_header" -d "{\"status\":\"promise\",\"promised\":\"$today\",\"note\":\"Batch due\"}" "$base/reply"
check 404 -H "$reply_header" "$base/reply"
paused
age_contacts
paused
sql -c "UPDATE ar_reminders SET promised=current_date-1 WHERE invoice_id='inv'"
owner 200 "$queue?status=missed"
grep -q '"overduePromises":1' "$tmp/body"
prepare_reminder voice
check 200 -H "$reply_header" -d '{"status":"dispute","promised":"","note":"Quantity mismatch"}' "$base/reply"
owner 200 "$queue?status=dispute"
grep -q '"disputes":1' "$tmp/body"
review_contact 2
prepare_reminder whatsapp
check 200 -H "$reply_header" -d '{"status":"paid","promised":"","note":"UTR123"}' "$base/reply"
test "$(sql -Atc "SELECT open_cents FROM invoices WHERE invoice_id='inv'")" = 9900
owner 200 "$queue/trail?invoice=inv"
grep -q 'UTR123' "$tmp/body"
owner 200 "$base/t/two/collections/trail?invoice=inv"
test "$(cat "$tmp/body")" = '[]'
review_contact 3
prepare_reminder email
owner 200 -d "$payload" "$queue/revoke"
check 404 -H "$reply_header" "$base/reply"
prepare_reminder voice
sql -c "UPDATE invoices SET open_cents=0, paid_at=current_date WHERE invoice_id='inv'"
check 404 -H "$reply_header" "$base/reply"
owner 200 "$queue"
grep -q '"paid90":1' "$tmp/body"
owner 200 "$queue?status=settled"
grep -q '"status":"settled"' "$tmp/body"
grep -q '"onTime":1' "$tmp/body"
owner 200 "$queue/trail?invoice=inv"
grep -q 'UTR123' "$tmp/body"
echo "Collections smoke test passed"
