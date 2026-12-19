#!/usr/bin/env bash
# Run every service as a local process (no Docker): CI, and machines where Docker is not available.
#   scripts/services.sh start | stop       needs Postgres at $DATABASE_URL, built jars and the Rust binary
set -euo pipefail
R=$(cd "$(dirname "$0")/.." && pwd)
D=${DATA_DIR:-$R/data/local}; L=${LOG_DIR:-$D/logs}; mkdir -p "$D" "$L"
export DATABASE_URL=${DATABASE_URL:-jdbc:postgresql://localhost:5432/i2c} DB_USER=${DB_USER:-i2c} DB_PASSWORD=${DB_PASSWORD:-i2c} DATA_DIR=$D
BIN=$R/rust/compute-mcp/target/release/compute-mcp; J=$R/scala
stop() { pkill -f "$BIN" 2>/dev/null || true; pkill -f "$J/(erp-ar|erp-ap|gateway|api)/target" 2>/dev/null || true; }
if [ "${1:-start}" = stop ]; then stop; exit 0; fi
stop; sleep 1
H="ALLOWED_HOSTS=localhost,127.0.0.1"
env SERVER=bank-remittance PORT=8101 INBOX_DIR=$D/inbox PROFILES_DIR=$R/config/bank-profiles EVENT_PROFILES_DIR=$R/config/event-profiles $H nohup "$BIN" >"$L/bank.log" 2>&1 &
env SERVER=scoring PORT=8102 $H nohup "$BIN" >"$L/scoring.log" 2>&1 &
env SERVER=payments PORT=8103 OUTBOX_DIR=$D/outbox CORRIDORS_DIR=$R/config/corridors PROCESSOR_PROFILES_DIR=$R/config/processor-profiles $H nohup "$BIN" >"$L/payments.log" 2>&1 &
(cd "$R/rust/compute-mcp" && exec env SERVER=documents PORT=8104 $H nohup "$BIN") </dev/null >"$L/documents.log" 2>&1 &
PORT=8105 nohup java -jar "$J/erp-ar/target/scala-3.7.3/erp-ar.jar" >"$L/erp-ar.log" 2>&1 &
PORT=8106 nohup java -jar "$J/erp-ap/target/scala-3.7.3/erp-ap.jar" >"$L/erp-ap.log" 2>&1 &
PORT=8080 POLICY_FILE=$J/gateway/policy.json UPSTREAMS="bank-remittance=http://localhost:8101/mcp,scoring=http://localhost:8102/mcp,payments=http://localhost:8103/mcp,documents=http://localhost:8104/mcp,erp-ar=http://localhost:8105/mcp,erp-ap=http://localhost:8106/mcp" \
  nohup java -jar "$J/gateway/target/scala-3.7.3/gateway.jar" >"$L/gateway.log" 2>&1 &
for p in 8101 8102 8103 8104 8105 8106 8080; do for i in $(seq 1 60); do (exec 3<>/dev/tcp/127.0.0.1/$p) 2>/dev/null && break; sleep 1; done; done
if [ "${WITH_API:-1}" = 1 ]; then
  GATEWAY_URL=http://localhost:8080 PORT=8090 I2C_AUTH=${I2C_AUTH:-password} I2C_DEMO=${I2C_DEMO:-true} ADMIN_TOKEN=${ADMIN_TOKEN:-local-admin-token-0123456789abcdef} \
    nohup java -jar "$J/api/target/scala-3.7.3/api.jar" >"$L/api.log" 2>&1 &
  for i in $(seq 1 60); do curl -sf localhost:8090/api/health >/dev/null && break; sleep 1; done
fi
echo "services up (logs in $L)"
