#!/bin/bash
# End-to-end OIDC/OAuth 2.0 (Authorization Code + PKCE S256) smoke test against the real Next.js BFF and Scala API.
# Run from repo root after `sbt api/compile` and `npm --prefix web run build`.
set -eu

tmp=$(mktemp -d)
pw=$(openssl rand -hex 24)
db=$(docker run --rm -d -e POSTGRES_PASSWORD="$pw" -p 127.0.0.1::5432 postgres:16-alpine)
cleanup() {
  for pid in ${webpid:-} ${apipid:-} ${oidcpid:-}; do kill "$pid" 2>/dev/null || true; done
  docker stop "$db" >/dev/null 2>&1 || true
  rm -rf "$tmp"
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

export MOCK_OIDC_PORT=18920
export MOCK_OIDC_CLIENT_ID=i2c-test-client
export MOCK_OIDC_CLIENT_SECRET=i2c-test-secret
node tests/mock-oidc.mjs >"$tmp/oidc.log" 2>&1 &
oidcpid=$!
for i in {1..30}; do curl -fs "http://127.0.0.1:$MOCK_OIDC_PORT/.well-known/openid-configuration" >/dev/null && break; sleep 0.5; done

unset I2C_USERS ADMIN_TOKEN RESEND_API_KEY I2C_EMAIL_FROM I2C_PUBLIC_URL
export I2C_KEY=$(openssl rand -hex 32)
export I2C_NAME="Priya Key"
export I2C_OIDC_ISSUER="http://127.0.0.1:$MOCK_OIDC_PORT"
export I2C_OIDC_CLIENT_ID="$MOCK_OIDC_CLIENT_ID"
export I2C_OIDC_CLIENT_SECRET="$MOCK_OIDC_CLIENT_SECRET"
export I2C_OIDC_AUDIENCE="$MOCK_OIDC_CLIENT_ID"
export I2C_OIDC_SCOPES="openid profile email offline_access"
export I2C_OIDC_USERS='[{"email":"anita@firm.com","role":"manager","companies":["*"],"name":"Anita OIDC"},{"domain":"firm.com","group":"i2c-approvers","role":"approver","companies":["one"]}]'

java -cp "scala/api/target/scala-3.7.3/classes:$(cat scala/api/target/streams/compile/dependencyClasspath/_global/streams/export)" i2c.server.Api >"$tmp/api.log" 2>&1 &
apipid=$!

(cd web && I2C_API_URL=http://127.0.0.1:18909 exec node_modules/.bin/next start -H 127.0.0.1 -p 18910) >"$tmp/web.log" 2>&1 &
webpid=$!

base=http://127.0.0.1:18910/api
for i in {1..30}; do curl -fs "$base/health" >/dev/null && break; sleep 1; done

sql -c "INSERT INTO module_payments(product,payment_ref,starts_at,ends_at) VALUES ('ap','test',now(),now()+interval '1 day')"
fail() {
  echo "FAILED: $1"
  cat "$tmp/body" "$tmp/oidc.log" "$tmp/api.log" "$tmp/web.log" 2>/dev/null || true
  exit 1
}

check() {
  expected=$1; shift
  actual=$(curl -sS -o "$tmp/body" -w '%{http_code}' "$@")
  [ "$actual" = "$expected" ] || fail "Expected $expected, got $actual (line ${BASH_LINENO[0]})"
}

set_user() {
  curl -fsS -X POST -H 'Content-Type: application/json' -d "$1" "http://127.0.0.1:$MOCK_OIDC_PORT/__set_user" >/dev/null
}

# Performs GET /api/auth/login -> GET IdP /authorize -> GET /api/auth/callback, leaving cookies in $1 and final Location in $LAST_LOC
oidc_login() {
  jar=$1
  next=${2:-/}
  rm -f "$jar"
  loc1=$(curl -sS -c "$jar" -D - -o /dev/null "$base/auth/login?next=$next" | awk -F': ' 'tolower($1)=="location"{sub(/\r$/,"",$2); print $2}')
  [ -n "$loc1" ] || fail "No redirect from /api/auth/login"
  loc2=$(curl -sS -D - -o /dev/null "$loc1" | awk -F': ' 'tolower($1)=="location"{sub(/\r$/,"",$2); print $2}')
  [ -n "$loc2" ] || fail "No redirect from mock IdP /authorize"
  LAST_LOC=$(curl -sS -b "$jar" -c "$jar" -D - -o /dev/null "$loc2" | awk -F': ' 'tolower($1)=="location"{sub(/\r$/,"",$2); print $2}')
}

# 1. Auth config advertises both OIDC and workspace key login
check 200 "$base/auth/config"
grep -q '"oidc":true' "$tmp/body" || fail "Expected oidc:true in /api/auth/config"
grep -q '"keyEnabled":true' "$tmp/body" || fail "Expected keyEnabled:true in /api/auth/config"

# 2. Authorized manager (email rule) signs in and sees both companies
set_user '{"sub":"u-anita","email":"anita@firm.com","email_verified":true,"name":"Anita Rao","groups":[],"ttlSec":3600,"badNonce":false}'
oidc_login "$tmp/anita.jar" "/onboard"
echo "$LAST_LOC" | grep -q '/onboard$' || fail "Expected redirect to /onboard, got $LAST_LOC"
check 200 -b "$tmp/anita.jar" "$base/me"
grep -q '"name":"Anita OIDC"' "$tmp/body" || fail "Expected mapped name Anita OIDC"
grep -q '"auth":"oidc"' "$tmp/body" || fail "Expected auth:oidc"
grep -q '"canCreate":true' "$tmp/body" || fail "Expected canCreate:true"
check 200 -b "$tmp/anita.jar" "$base/tenants"
grep -q First "$tmp/body" && grep -q Second "$tmp/body" || fail "Expected both tenants for Anita"
check 200 -X DELETE -b "$tmp/anita.jar" "$base/session"
check 401 -b "$tmp/anita.jar" "$base/tenants"

# 3. Approver matched via domain + group sees only company 'one' and enforces separation of duties
set_user '{"sub":"u-mira","email":"mira@firm.com","email_verified":true,"name":"Mira OIDC","groups":["i2c-approvers"],"ttlSec":3600,"badNonce":false}'
oidc_login "$tmp/mira.jar"
check 200 -b "$tmp/mira.jar" "$base/tenants"
grep -q First "$tmp/body" || fail "Expected tenant First for Mira"
if grep -q Second "$tmp/body"; then fail "Mira must not see tenant Second"; fi
check 404 -b "$tmp/mira.jar" "$base/t/two/runs"
check 403 -b "$tmp/mira.jar" -X POST "$base/t/one/runs/propose"
check 200 -b "$tmp/mira.jar" -d '{"approver":"Spoof"}' "$base/t/one/runs/r1/approve"
test "$(sql -Atc "SELECT approver FROM approvals WHERE subject='r1'")" = "Mira OIDC" || fail "Expected server-supplied approver Mira OIDC"

# 4. Unauthorized user is denied (default deny)
set_user '{"sub":"u-stranger","email":"stranger@other.com","email_verified":true,"name":"Stranger","groups":[],"ttlSec":3600,"badNonce":false}'
oidc_login "$tmp/stranger.jar"
echo "$LAST_LOC" | grep -q 'auth_error=not_allowed' || fail "Expected auth_error=not_allowed, got $LAST_LOC"
check 401 -b "$tmp/stranger.jar" "$base/tenants"

# 5. Unverified email is denied
set_user '{"sub":"u-unverified","email":"anita@firm.com","email_verified":false,"name":"Fake Anita","groups":[],"ttlSec":3600,"badNonce":false}'
oidc_login "$tmp/unverified.jar"
echo "$LAST_LOC" | grep -q 'auth_error=not_allowed' || fail "Expected auth_error=not_allowed for unverified email, got $LAST_LOC"
check 401 -b "$tmp/unverified.jar" "$base/tenants"

# 6. Tampered state is rejected
rm -f "$tmp/state.jar"
loc1=$(curl -sS -c "$tmp/state.jar" -D - -o /dev/null "$base/auth/login" | awk -F': ' 'tolower($1)=="location"{sub(/\r$/,"",$2); print $2}')
loc2=$(curl -sS -D - -o /dev/null "$loc1" | awk -F': ' 'tolower($1)=="location"{sub(/\r$/,"",$2); print $2}')
tampered=$(echo "$loc2" | sed 's/state=[^&]*/state=tampered/')
loc3=$(curl -sS -b "$tmp/state.jar" -D - -o /dev/null "$tampered" | awk -F': ' 'tolower($1)=="location"{sub(/\r$/,"",$2); print $2}')
echo "$loc3" | grep -q 'auth_error=invalid_state' || fail "Expected auth_error=invalid_state, got $loc3"

# 7. Mismatched nonce in ID token is rejected
set_user '{"sub":"u-anita","email":"anita@firm.com","email_verified":true,"name":"Anita Rao","groups":[],"ttlSec":3600,"badNonce":true}'
oidc_login "$tmp/nonce.jar"
echo "$LAST_LOC" | grep -q 'auth_error=invalid_state' || fail "Expected auth_error=invalid_state for bad nonce, got $LAST_LOC"
check 401 -b "$tmp/nonce.jar" "$base/tenants"

# 8. Short-lived ID token refreshes silently via refresh_token
set_user '{"sub":"u-anita","email":"anita@firm.com","email_verified":true,"name":"Anita Rao","groups":[],"ttlSec":2,"badNonce":false}'
oidc_login "$tmp/refresh.jar"
sleep 3
check 200 -b "$tmp/refresh.jar" "$base/me"
grep -q '"auth":"oidc"' "$tmp/body" || fail "Expected refreshed OIDC session to stay valid"

# 9. Workspace Bearer key continues to work alongside OIDC
check 200 -H "Authorization: Bearer $I2C_KEY" "$base/me"
grep -q '"auth":"key"' "$tmp/body" || fail "Expected auth:key for workspace Bearer key"
grep -q '"name":"Priya Key"' "$tmp/body" || fail "Expected workspace key owner name"

echo "OIDC end-to-end smoke test passed"
