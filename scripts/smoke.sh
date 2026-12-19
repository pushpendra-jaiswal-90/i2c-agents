#!/bin/bash
# Smoke test of the API routes over HTTP, signed in as each role with the demo sign-ins. Needs services.sh and e2e.sh first.
# Smoke test of the TOGAF routes over HTTP, signed in as different roles.
B=${API:-http://localhost:8090}/api; CR=${DATA_DIR:?}/credentials/demo-users.txt
PSQL_URL=${PSQL_URL:-postgresql://i2c:i2c@localhost:5432/i2c}
pw() { awk -v u="$1" '$1==u{print $4}' $CR; }
login() { curl -s -X POST $B/login -H 'content-type: application/json' -d "{\"username\":\"$1\",\"password\":\"$(pw $1)\"}" | sed -n 's/.*"token":"\([^"]*\)".*/\1/p'; }
code() { local tok=$1 m=$2 p=$3 d=${4:-}; if [ -n "$d" ]; then curl -s -o /tmp/smoke.out -w '%{http_code}' -X $m "$B$p" -H "authorization: Bearer $tok" -H 'content-type: application/json' -d "$d"; else curl -s -o /tmp/smoke.out -w '%{http_code}' -X $m "$B$p" -H "authorization: Bearer $tok"; fi; }
fails=0
psql "$PSQL_URL" -qAtc "delete from tenant_policy where tenant_id in ('acme-us','acme-in')" >/dev/null
expect() { local want=$1 who=$2; shift 2; local got=$(code "${TOK[$who]}" "$@"); if [ "$got" = "$want" ]; then echo "ok   $want $who $1 $2"; else echo "FAIL want $want got $got  $who $1 $2: $(head -c 200 /tmp/smoke.out)"; fails=$((fails+1)); fi; }
declare -A TOK
for u in cash.analyst controller ai.engineer platform.admin owner collector billing credit.manager deductions.analyst ar.manager sharma-ca.partner sharma-ca.exec; do TOK[$u]=$(login $u); [ -z "${TOK[$u]}" ] && echo "login failed $u"; done
TOK[bad]=s.nope
bad=$(curl -s -o /dev/null -w '%{http_code}' -X POST $B/login -H 'content-type: application/json' -d '{"username":"owner","password":"wrong"}'); echo "wrong password -> $bad"
expect 401 bad GET /me
expect 200 cash.analyst GET /me
expect 200 cash.analyst GET /t/acme-us/controls
expect 403 cash.analyst POST /t/acme-us/controls/kill/cash_application '{"on":true,"reason":"test"}'
expect 403 controller POST /t/acme-us/controls/kill/cash_application '{"on":true,"reason":"smoke test"}'

expect 200 ar.manager GET /t/acme-us/controls
expect 200 controller GET /t/acme-us/audit/verify
expect 200 ai.engineer GET /t/acme-us/models
expect 200 ai.engineer GET /t/acme-us/evaluation
expect 200 deductions.analyst GET /t/acme-us/deductions
expect 200 deductions.analyst POST /t/acme-us/deductions/run
expect 200 cash.analyst GET /t/acme-us/unapplied
expect 200 billing GET /t/acme-in/invoice-quality
expect 200 billing POST /t/acme-in/invoice-quality/check-recent
expect 200 cash.analyst GET /t/acme-us/memory
expect 200 credit.manager POST /t/acme-in/credit/propose
expect 200 credit.manager GET /t/acme-in/credit
expect 200 collector POST /t/acme-in/forecast/run
expect 200 collector GET /t/acme-in/worklist
expect 200 cash.analyst GET /t/acme-in/remittances
expect 200 platform.admin GET /t/acme-us/integrations
expect 403 cash.analyst GET /t/acme-us/people
expect 200 platform.admin GET /t/acme-us/people
expect 200 sharma-ca.exec GET /t/sharma-ca/practice/today
expect 404 sharma-ca.exec GET /t/acme-us/controls
expect 403 cash.analyst GET /t/acme-us/practice/today
expect 200 sharma-ca.partner GET /t/sharma-ca/practice/tds
expect 200 sharma-ca.partner GET /t/sharma-ca/practice/bills
expect 403 cash.analyst PUT /t/acme-us/secrets/bank.api-key '{"value":"sk_test_123456"}'
expect 200 platform.admin PUT /t/acme-us/secrets/bank.api-key '{"value":"sk_test_123456"}'
expect 200 platform.admin GET /t/acme-us/secrets
grep -q sk_test_123456 /tmp/smoke.out && { echo "FAIL secret value listed"; fails=$((fails+1)); }
psql "$PSQL_URL" -Atc "select encode(ciphertext,'escape') from secrets where name='bank.api-key'" | grep -q sk_test && { echo "FAIL secret stored in clear"; fails=$((fails+1)); }
expect 200 platform.admin DELETE /t/acme-us/secrets/bank.api-key
expect 200 cash.analyst POST /t/acme-us/cases/CASE-acme-us-BREF0024/investigate
expect 404 cash.analyst POST /t/acme-us/cases/CASE-acme-in-634912345609/investigate
expect 200 collector POST /t/acme-in/replies '{"sender":"ap@kiranamart.example","subject":"Re: INV-IN-1014","body":"We will pay INV-IN-1014 on 30/12/2026."}'
expect 200 collector GET /t/acme-in/replies
expect 200 ar.manager POST /t/acme-us/controls/kill/cash_application '{"on":true,"reason":"smoke test"}'
expect 409 cash.analyst POST /t/acme-us/cases/CASE-acme-us-BREF0024/investigate
psql "$PSQL_URL" -qAtc "delete from tenant_policy where tenant_id='acme-us'"
echo "failures: $fails"; [ "$fails" = 0 ]
