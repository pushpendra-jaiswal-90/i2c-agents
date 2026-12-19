#!/usr/bin/env bash
# End to end on a running stack: seed, cash application for both demo tenants, approvals, AP run, bank simulation,
# the release gate, the practice edition. Exit code 0 only if the gates pass.
set -euo pipefail
R=$(cd "$(dirname "$0")/.." && pwd)
export GATEWAY_URL=${GATEWAY_URL:-http://localhost:8080} I2C_DEMO=true
A() { java -jar "$R/scala/agents/target/scala-3.7.3/agents.jar" "$@"; }
A seed reset | tail -3
A cash run --tenant acme-us | grep summary; A cash run --tenant acme-in | grep summary
A cash approve --case CASE-acme-us-BREF0029 --approver "AR controller"; A cash approve --case CASE-acme-in-UTIBR52026121500000110 --approver "AR controller"
A cash resume --tenant acme-us | tail -1; A cash resume --tenant acme-in | tail -1
A ap propose --tenant acme-in | tail -1
for r in $(psql "${PSQL_URL:-postgresql://i2c:i2c@localhost:5432/i2c}" -Atc "select run_id from payment_runs where tenant_id='acme-in' and status='draft' order by 1"); do A ap approve --run "$r" --approver CFO | tail -1; done
A ap release --tenant acme-in | tail -1
A bank-sim --tenant acme-in | tail -1
for f in "$DATA_DIR"/bank-responses/acme-in/pain002-*.xml; do A ap status --tenant acme-in --file "$f" | tail -1; done
out=$(A evaluate); echo "$out" | tail -12
echo "$out" | grep -q "RELEASE GATE: PASS"
p=$(A practice evaluate); echo "$p" | tail -1; echo "$p" | grep -q "PASS"
for t in acme-us acme-in sharma-ca; do v=$(A audit verify --tenant $t); echo "$t: $v"; echo "$v" | grep -q intact; done
