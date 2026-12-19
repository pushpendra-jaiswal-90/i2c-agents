#!/bin/bash
# Run from repo root after sbt api/compile and a production web build.
set -eu
tmp=$(mktemp -d)
pw=$(openssl rand -hex 24)
db=$(docker run --rm -d -e POSTGRES_PASSWORD="$pw" -p 127.0.0.1::5432 postgres:16-alpine)
cleanup() {
  for pid in ${voicepid:-} ${webpid:-} ${apipid:-}; do kill "$pid" 2>/dev/null || true; done
  docker stop "$db" >/dev/null
}
trap cleanup EXIT
export DATABASE_URL="jdbc:postgresql://127.0.0.1:$(docker port "$db" 5432/tcp | cut -d: -f2)/postgres"
export DB_USER=postgres DB_PASSWORD="$pw" PORT=18909 DATA_DIR="$tmp"
for i in {1..40}; do docker exec "$db" pg_isready -h 127.0.0.1 -U postgres >/dev/null && break; sleep 1; done
sql() { docker exec -i "$db" psql -v ON_ERROR_STOP=1 -q -U postgres "$@"; }
sql < db/init.sql
sql <<'SQL'
INSERT INTO tenants(tenant_id,name,country,base_currency) VALUES ('one','First','IN','INR'),('two','Second','IN','INR');
INSERT INTO tenant_bank_accounts VALUES ('one','acct','test','123','test','INR','upload','pain.001');
INSERT INTO payment_runs(run_id,tenant_id,account_id,status,total_cents,currency_mix) VALUES ('r1','one','acct','draft',100,'INR');
SQL
unset I2C_KEY ADMIN_TOKEN RESEND_API_KEY I2C_EMAIL_FROM I2C_PUBLIC_URL
export I2C_BILLING_TOKEN=$(openssl rand -hex 32)
export I2C_VOICE_TOKEN=$(openssl rand -hex 32) I2C_VOICE_HOST=127.0.0.1
key=$(openssl rand -hex 32)
export I2C_USERS="[{\"name\":\"Mira\",\"key\":\"$key\",\"role\":\"approver\",\"companies\":[\"one\"]}]"
start_api() {
java -cp "scala/api/target/scala-3.7.3/classes:$(cat scala/api/target/streams/compile/dependencyClasspath/_global/streams/export)" i2c.server.Api >"$tmp/api.log" 2>&1 &
apipid=$!
}
start_api
(cd web && I2C_API_URL=http://127.0.0.1:18909 exec node_modules/.bin/next start -H 127.0.0.1 -p 18910) >"$tmp/web.log" 2>&1 &
webpid=$!
base=http://127.0.0.1:18910/api
for i in {1..30}; do curl -fs "$base/health" >/dev/null && break; sleep 1; done
check() {
  expected=$1; shift
  actual=$(curl -sS -o "$tmp/body" -w '%{http_code}' "$@")
  if [ "$actual" != "$expected" ]; then echo "Expected $expected, got $actual near lines ${BASH_LINENO[*]}"; cat "$tmp/body" "$tmp/api.log" "$tmp/web.log"; exit 1; fi
}
check 401 "$base/tenants"
check 200 -c "$tmp/session" -X POST -H "Authorization: Bearer $key" "$base/session"
check 200 -b "$tmp/session" "$base/tenants"
grep -q First "$tmp/body"
if grep -q Second "$tmp/body"; then exit 1; fi
check 403 -b "$tmp/session" "$base/t/one/voice"
check 404 -b "$tmp/session" "$base/t/two/runs"
check 403 -b "$tmp/session" -X POST "$base/t/one/runs/propose"
check 403 -b "$tmp/session" -d '{}' "$base/t/one/runs/r1/approve"
sql -c "INSERT INTO module_payments(product,payment_ref,starts_at,ends_at) VALUES ('ap','initial','2020-01-01','2099-01-01')"
check 200 -b "$tmp/session" -d '{"approver":"Spoof"}'  "$base/t/one/runs/r1/approve"
test "$(sql -Atc 'SELECT approver FROM approvals')" = Mira
check 200 -X DELETE -b "$tmp/session" "$base/session"
check 401 -b "$tmp/session" "$base/tenants"
# Start the same service in individual mode. The owner can see both clients
# and approve a draft without supplying an approver name or a second credential.
kill "$apipid"
wait "$apipid" || true
unset I2C_USERS
export I2C_KEY=$(openssl rand -hex 32) I2C_NAME="Priya Shah"
start_api
for i in {1..30}; do curl -fs "$base/health" >/dev/null && break; sleep 1; done
check 401 -H "Authorization: Bearer $key" "$base/tenants"
check 200 -c "$tmp/session" -X POST -H "Authorization: Bearer $I2C_KEY" "$base/session"
check 200 -b "$tmp/session" "$base/tenants"
grep -q First "$tmp/body"
grep -q Second "$tmp/body"
source tests/billing.sh
sql -c "INSERT INTO payment_runs(run_id,tenant_id,account_id,status,total_cents,currency_mix) VALUES ('r2','one','acct','draft',100,'INR')"
check 200 -b "$tmp/session" -X POST "$base/t/one/runs/r2/approve"
test "$(sql -Atc "SELECT approver FROM approvals WHERE subject='r2'")" = "Priya Shah"
source tests/marketplace.sh
source tests/voice.sh
source tests/collections.sh
echo "Workspace smoke test passed"
