#!/bin/bash
# Bookkeeping connectors end to end: the API against a Tally stand-in (tests/mock-tally.mjs), MariaDB holding MCSCA's
# tables (tests/mcs-fixture.sql) and sandbox books. Checks reconciliation numbers, permissions, voucher export to Tally
# (and that Tally's bills settle and the next sync agrees), the MCSCA voucher file, and that nothing is sent twice.
# Also: paid-up parties get their book ledger, reapplied cash is a Journal with no bank line, nothing is exported
# without export_from (and nothing before it), Send sends only the vouchers named, live Tally needs its company.
# Run from the repository root after `cd scala && sbt api/compile`. Needs Docker and Node.
set -eu
tmp=$(mktemp -d)
pw=$(openssl rand -hex 24)
mpw=$(openssl rand -hex 16)
db=$(docker run --rm -d -e POSTGRES_PASSWORD="$pw" -p 127.0.0.1::5432 postgres:16-alpine)
mcs=$(docker run --rm -d -e MARIADB_ROOT_PASSWORD="$mpw" -e MARIADB_DATABASE=mcsca -p 127.0.0.1::3306 mariadb:11)
cleanup() {
  for pid in ${apipid:-} ${tallypid:-}; do kill "$pid" 2>/dev/null || true; done
  docker stop "$db" "$mcs" >/dev/null
}
trap cleanup EXIT
export DATABASE_URL="jdbc:postgresql://127.0.0.1:$(docker port "$db" 5432/tcp | cut -d: -f2)/postgres"
export DB_USER=postgres DB_PASSWORD="$pw" PORT=18929 DATA_DIR="$tmp/data"
mport=$(docker port "$mcs" 3306/tcp | cut -d: -f2)
tport=18928
for i in {1..40}; do docker exec "$db" pg_isready -h 127.0.0.1 -U postgres >/dev/null 2>&1 && break; sleep 1; done
for i in {1..90}; do docker exec "$mcs" mariadb -uroot -p"$mpw" -e "SELECT 1" >/dev/null 2>&1 && break; sleep 1; done
sql() { docker exec -i "$db" psql -v ON_ERROR_STOP=1 -q -U postgres "$@"; }
docker exec -i "$mcs" mariadb -uroot -p"$mpw" mcsca < tests/mcs-fixture.sql
rpw=$(openssl rand -hex 16)
docker exec -i "$mcs" mariadb -uroot -p"$mpw" -e "CREATE USER 'i2c_ro'@'%' IDENTIFIED BY '$rpw'; GRANT SELECT ON mcsca.* TO 'i2c_ro'@'%';"
sql < db/init.sql
sql <<'SQL'
INSERT INTO tenants(tenant_id,name,country,base_currency) VALUES ('books','Books Test','IN','INR'),('other','Other','IN','INR');
INSERT INTO customers(customer_id,tenant_id,name,gstin) VALUES ('C1','books','Kirana King Pvt Ltd','27AAACK1234A1Z5'),('C2','books','Raj Stores',NULL),('C3','books','New Shop',NULL);
INSERT INTO invoices(invoice_id,tenant_id,customer_id,currency,amount_cents,taxable_cents,open_cents,invoice_date,due_date) VALUES
  ('INV-101','books','C1','INR',10000000,10000000,10000000,'2026-12-01','2026-12-31'),
  ('INV-102','books','C1','INR',5000000,5000000,4000000,'2026-12-05','2027-01-04'),
  ('INV-105','books','C1','INR',3000000,3000000,0,'2026-12-10','2027-01-09'),
  ('INV-103','books','C2','INR',2000000,2000000,2000000,'2026-12-02','2027-01-01'),
  ('INV-104','books','C3','INR',500000,500000,500000,'2026-12-03','2027-01-02'),
  ('INV-USD','books','C2','USD',100000,100000,100000,'2026-12-03','2027-01-02');
INSERT INTO postings(posting_id,tenant_id,payment_ref,idempotency_key,currency,total_cents) VALUES ('P1','books','UTR-P1','k1','INR',1000000),('P2','books','UTR-P2','k2','INR',2970000);
INSERT INTO applications(posting_id,invoice_id,applied_cents,deduction_cents) VALUES ('P1','INV-102',1000000,0),('P2','INV-105',2970000,30000);
-- booked before export_from (by hand, before i2c exported anything): never becomes a voucher
INSERT INTO postings(posting_id,tenant_id,payment_ref,idempotency_key,currency,total_cents,created_at) VALUES ('P0','books','UTR-P0','k0','INR',100000,'2026-11-15');
INSERT INTO applications(posting_id,invoice_id,applied_cents,deduction_cents) VALUES ('P0','INV-101',100000,0);
INSERT INTO tds_receivable(tenant_id,payment_ref,invoice_id,customer_id,amount_cents,rate_code) VALUES ('books','UTR-P2','INV-105','C1',30000,'194Q');
INSERT INTO vendors(vendor_id,tenant_id,name,country,currency) VALUES ('V1','books','Steel Supply Co','IN','INR'),('V2','books','Office Mart Private Limited','IN','INR');
INSERT INTO bills(bill_id,tenant_id,vendor_id,vendor_bill_no,bill_date,due_date,currency,gross_cents,taxable_cents,open_cents,status) VALUES
  ('B1','books','V1','SS/77','2026-12-03','2027-01-02','INR',8000000,8000000,8000000,'approved'),
  ('B2','books','V2','OM-9','2026-12-04','2027-01-03','INR',1000000,1000000,0,'paid');
INSERT INTO tenant_bank_accounts VALUES ('books','hdfc','HDFC Bank','123','HDFC0000001','INR','upload','pain.001');
INSERT INTO payment_runs(run_id,tenant_id,account_id,status,total_cents,currency_mix,released_at) VALUES ('RUN1','books','hdfc','settled',990000,'INR',now());
INSERT INTO payments(payment_id,run_id,tenant_id,vendor_id,currency,amount_cents,rail,status,bank_ref) VALUES ('PAY1','RUN1','books','V2','INR',990000,'NEFT','settled','UTR123');
INSERT INTO payment_lines(payment_id,bill_id,gross_cents,tds_cents,tds_section,paid_cents) VALUES ('PAY1','B2',1000000,10000,'194C',990000);
SQL
unset I2C_KEY ADMIN_TOKEN I2C_DEMO
export I2C_BILLING_TOKEN=$(openssl rand -hex 32) I2C_MASTER_KEYS="v1:$(openssl rand -base64 32)"
mk=$(openssl rand -hex 32); ok=$(openssl rand -hex 32); vk=$(openssl rand -hex 32)
export I2C_USERS="[{\"name\":\"Anita\",\"role\":\"manager\",\"companies\":[\"*\"],\"key\":\"$mk\"},{\"name\":\"Dev\",\"role\":\"operator\",\"companies\":[\"books\"],\"key\":\"$ok\"},{\"name\":\"Vee\",\"role\":\"viewer\",\"companies\":[\"books\"],\"key\":\"$vk\"}]"
node tests/mock-tally.mjs $tport >"$tmp/tally.log" 2>&1 &
tallypid=$!
for i in {1..20}; do grep -q "mock Tally on" "$tmp/tally.log" && break; kill -0 $tallypid 2>/dev/null || break; sleep 0.5; done
grep -q "mock Tally on" "$tmp/tally.log" || { cat "$tmp/tally.log"; echo "FAIL: the Tally stand-in did not start on port $tport"; exit 1; }
java -cp "scala/api/target/scala-3.7.3/classes:$(cat scala/api/target/streams/compile/dependencyClasspath/_global/streams/export)" i2c.server.Api >"$tmp/api.log" 2>&1 &
apipid=$!
base=http://127.0.0.1:$PORT/api
for i in {1..60}; do curl -fs "$base/health" >/dev/null && break; sleep 1; done
fail() { echo "FAIL: $*"; echo "--- body"; cat "$tmp/body"; echo; echo "--- api log"; tail -40 "$tmp/api.log"; exit 1; }
check() {
  expected=$1; shift
  actual=$(curl -sS -o "$tmp/body" -w '%{http_code}' "$@")
  [ "$actual" = "$expected" ] || fail "expected $expected, got $actual (line ${BASH_LINENO[0]})"
}
M=(-H "Authorization: Bearer $mk" -H "Content-Type: application/json")
O=(-H "Authorization: Bearer $ok" -H "Content-Type: application/json")
V=(-H "Authorization: Bearer $vk" -H "Content-Type: application/json")
q() { node -e "const d=JSON.parse(require('fs').readFileSync('$tmp/body','utf8')); const r=($1); console.log(typeof r==='object'?JSON.stringify(r):r)"; }
expect() { got=$(q "$1"); [ "$got" = "$2" ] || fail "$1: expected $2, got $got (line ${BASH_LINENO[0]})"; }
book() { echo "d.books.find(b=>b.connector.id==='$1')"; }

sql -c "INSERT INTO module_payments(product,payment_ref,starts_at,ends_at) VALUES ('ar','t','2020-01-01','2099-01-01'),('ap','t','2020-01-01','2099-01-01')"

# no connectors yet: an empty dashboard, readable by a viewer
check 200 "${V[@]}" "$base/t/books/bookkeeping"
expect "d.books.length" 0
expect "d.modules.join()" "ar,ap"

# connectors: credentials never in the config, live MCSCA needs its database settings
check 409 "${M[@]}" -X PUT -d '{"kind":"mcs","mode":"live","config":{"host":"h","password":"x"}}' "$base/t/books/integrations/connectors/mcs-bad"
grep -q secret_in_config "$tmp/body" || fail "credential accepted in connector config"
check 409 "${M[@]}" -X PUT -d '{"kind":"mcs","mode":"live","config":{"host":"h"}}' "$base/t/books/integrations/connectors/mcs-bad"
check 200 "${M[@]}" -X PUT -d "{\"value\":\"$rpw\"}" "$base/t/books/secrets/mcs.db.password"
# live Tally needs its company: without one, Tally reads and books into whichever company is open on that PC
check 409 "${M[@]}" -X PUT -d "{\"kind\":\"tally\",\"mode\":\"live\",\"config\":{\"url\":\"http://127.0.0.1:$tport\"}}" "$base/t/books/integrations/connectors/tally"
grep -q "live Tally needs company" "$tmp/body" || fail "live Tally accepted without a company"
check 409 "${M[@]}" -X PUT -d '{"kind":"tally","mode":"sandbox","config":{"export_from":"01/12/2026"}}' "$base/t/books/integrations/connectors/tally"
check 200 "${M[@]}" -X PUT -d "{\"kind\":\"tally\",\"mode\":\"live\",\"config\":{\"url\":\"http://127.0.0.1:$tport\",\"company\":\"Books Test\",\"export_from\":\"2026-12-01\",\"ledgers\":{\"bank\":\"HDFC Bank\"}}}" "$base/t/books/integrations/connectors/tally"
check 200 "${M[@]}" -X PUT -d "{\"kind\":\"mcs\",\"mode\":\"live\",\"config\":{\"host\":\"127.0.0.1\",\"port\":\"$mport\",\"database\":\"mcsca\",\"user\":\"i2c_ro\",\"password_secret\":\"mcs.db.password\",\"company\":\"01\",\"year\":\"2026\",\"export_from\":\"2026-12-01\",\"sales_books\":[\"SALE\"],\"purchase_books\":[\"PURC\"],\"debtor_groups\":[\"SD\"],\"creditor_groups\":[\"SC\"],\"receipt_book\":\"BANK\",\"payment_book\":\"BANK\",\"account_codes\":{\"Bank Account\":\"B001\"}}}" "$base/t/books/integrations/connectors/mcs"
check 200 "${M[@]}" -X PUT -d '{"kind":"tally","mode":"sandbox","config":{}}' "$base/t/books/integrations/connectors/tally-sample"

# permissions: a viewer cannot sync, an operator can sync but not send vouchers; another company's books are not reachable
check 403 "${V[@]}" -X POST -d '{}' "$base/t/books/bookkeeping/tally/sync"
check 404 "${M[@]}" -X POST -d '{}' "$base/t/other/bookkeeping/tally/sync"
check 404 "${M[@]}" -X POST -d '{}' "$base/t/books/bookkeeping/nope/sync"

# Tally, live: read groups, ledgers (answered in UTF-16) and bills, then reconcile
check 200 "${O[@]}" -X POST -d '{}' "$base/t/books/bookkeeping/tally/sync"
check 200 "${V[@]}" "$base/t/books/bookkeeping"
T=$(book tally)
expect "$T.synced" true
expect "$T.summary.ar.i2cOpen" 16500000
expect "$T.summary.ar.booksBalance" 20150000
expect "$T.summary.ar.difference" -3650000
expect "$T.summary.ar.skippedForeign" 1
expect "$T.summary.ap.difference" -1000000
expect "$T.mismatches.map(m=>m.side+':'+m.kind+':'+m.ref).sort().join()" "ap:party_only_in_books:,ar:amount_differs:INV-102,ar:missing_in_i2c:INV-105,ar:party_not_in_books:,ar:party_only_in_books:"
expect "$T.parties.find(p=>p.i2cId==='C1').matchedBy" gstin
expect "$T.parties.find(p=>p.i2cId==='C2').status" matched
expect "$T.exports.ready" 3
expect "$T.exports.readyItems.map(v=>v.side+':'+v.sourceId+':'+v.party+':'+v.amountCents).sort().join()" "ap:PAY1:Office Mart:1000000,ar:P1:Kirana King Private Limited:1000000,ar:P2:Kirana King Private Limited:3000000"

# preview sends nothing; an operator cannot send; the manager sends to Tally
check 200 "${O[@]}" -X POST -d '{}' "$base/t/books/bookkeeping/tally/preview"
expect "d.dryRun" true
grep -q 'REMOTEID=\\"i2c:books:ar:P1\\"' "$tmp/body" || fail "preview has no Tally voucher XML"
curl -fs "http://127.0.0.1:$tport/__vouchers" | grep -q '^\[\]$' || fail "preview reached Tally"
check 403 "${O[@]}" -X POST -d '{}' "$base/t/books/bookkeeping/tally/export"
check 200 "${V[@]}" "$base/t/books/bookkeeping"
ids=$(q "$T.exports.readyIds")
[ "$ids" = '["ar:P1","ar:P2","ap:PAY1"]' ] || fail "readyIds: $ids"
check 200 "${M[@]}" -X POST -d "{\"only\":$ids}" "$base/t/books/bookkeeping/tally/export"
expect "d.sent" 3
expect "d.failed" 0
curl -fs "http://127.0.0.1:$tport/__vouchers" > "$tmp/body"
expect "d.map(v=>v.id+':'+v.type).sort().join()" "i2c:books:ap:PAY1:Payment,i2c:books:ar:P1:Receipt,i2c:books:ar:P2:Receipt"
expect "d.find(v=>v.id.endsWith('P2')).entries.map(e=>e.ledger+'='+e.amount).sort().join()" "HDFC Bank=-2970000,Kirana King Private Limited=3000000,TDS Receivable=-30000"
expect "d.find(v=>v.id.endsWith('PAY1')).entries.map(e=>e.ledger+'='+e.amount).sort().join()" "HDFC Bank=990000,Office Mart=-1000000,TDS Payable=10000"
# the next sync sees the settled bills: only the two party differences are left; nothing is sent twice
check 200 "${O[@]}" -X POST -d '{}' "$base/t/books/bookkeeping/tally/sync"
check 200 "${V[@]}" "$base/t/books/bookkeeping"
expect "$T.mismatches.map(m=>m.side+':'+m.kind).sort().join()" "ar:party_not_in_books,ar:party_only_in_books"
expect "$T.summary.ap.difference" 0
expect "$T.exports.ready" 0
expect "$T.exports.byStatus.sent.n" 3
expect "$T.syncs.length" 2
check 200 "${M[@]}" -X POST -d '{}' "$base/t/books/bookkeeping/tally/export"
expect "d.sent" 0

# a voucher whose ledger Tally does not have is held back, never sent; a frozen period holds everything
sql -c "INSERT INTO postings(posting_id,tenant_id,payment_ref,idempotency_key,currency,total_cents) VALUES ('P3','books','UTR-P3','k3','INR',100000)"
sql -c "INSERT INTO applications(posting_id,invoice_id,applied_cents,deduction_cents) VALUES ('P3','INV-104',100000,0)"
check 200 "${V[@]}" "$base/t/books/bookkeeping"
expect "$T.exports.blocked" 1
expect "$T.exports.blockedItems[0].problems.join()" "no ledger 'New Shop' in the books"

# cash held on account and reapplied later (posting UTR-OLD~R1) is a Journal with no bank line: the bank had it already
sql -c "INSERT INTO on_account(tenant_id,payment_ref,customer_id,currency,amount_cents,kind,by_whom) VALUES ('books','UTR-OLD','C1','INR',500000,'held','test')"
sql -c "INSERT INTO on_account(tenant_id,payment_ref,customer_id,currency,amount_cents,kind,invoice_id,by_whom) VALUES ('books','UTR-OLD','C1','INR',-500000,'reapplied','INV-101','test')"
sql -c "INSERT INTO postings(posting_id,tenant_id,payment_ref,idempotency_key,currency,total_cents) VALUES ('P4','books','UTR-OLD~R1','k4','INR',500000)"
sql -c "INSERT INTO applications(posting_id,invoice_id,applied_cents,deduction_cents) VALUES ('P4','INV-101',500000,0)"
# and an ordinary receipt that arrives after the page was loaded
sql -c "INSERT INTO postings(posting_id,tenant_id,payment_ref,idempotency_key,currency,total_cents) VALUES ('P5','books','UTR-P5','k5','INR',100000)"
sql -c "INSERT INTO applications(posting_id,invoice_id,applied_cents,deduction_cents) VALUES ('P5','INV-103',100000,0)"
check 200 "${V[@]}" "$base/t/books/bookkeeping"
expect "$T.exports.readyItems.map(v=>v.sourceId+':'+v.type).sort().join()" "P4:Journal,P5:Receipt"
expect "$T.exports.readyItems.find(v=>v.sourceId==='P4').lines.map(l=>l.ledger+'='+l.debitCents+'/'+l.creditCents).sort().join()" "Kirana King Private Limited=0/500000,Kirana King Private Limited=500000/0"
# Send names what it sends: P5 was not confirmed, so it stays pending
check 200 "${M[@]}" -X POST -d '{"only":["ar:P4"]}' "$base/t/books/bookkeeping/tally/export"
expect "d.sent" 1
curl -fs "http://127.0.0.1:$tport/__vouchers" > "$tmp/body"
expect "d.find(v=>v.id.endsWith(':P4')).type" "Journal"
expect "d.find(v=>v.id.endsWith(':P4')).entries.map(e=>e.ledger+'='+e.amount+':'+e.bills.map(b=>b.type+' '+b.name).join()).sort().join()" "Kirana King Private Limited=-500000:On Account UTR-OLD,Kirana King Private Limited=500000:Agst Ref INV-101"
check 200 "${V[@]}" "$base/t/books/bookkeeping"
expect "$T.exports.readyItems.map(v=>v.sourceId).join()" "P5"

# MCSCA, live: MySQL tables read with a read-only account; the right company and year only
check 200 "${O[@]}" -X POST -d '{}' "$base/t/books/bookkeeping/mcs/sync"
check 200 "${V[@]}" "$base/t/books/bookkeeping"
C=$(book mcs)
expect "$C.connector.lastResult.startsWith('live: 4 parties, 4 outstanding bills read')" true
expect "$C.summary.ar.difference" 500000
expect "$C.summary.ar.partiesMatched" 2
expect "$C.summary.ap.difference" 0
expect "$C.mismatches.map(m=>m.side+':'+m.kind+':'+m.party).sort().join()" "ar:party_not_in_books:New Shop"
expect "$C.parties.find(p=>p.i2cId==='C1').bookKey" D001
# New Shop has no account in MCSCA: its voucher is held back, not written with the i2c name as the account code
expect "$C.exports.blockedItems.map(v=>v.sourceId+':'+v.problems.join()).join()" "P3:no ledger 'New Shop' in the books"
check 200 "${M[@]}" -X POST -d '{}' "$base/t/books/bookkeeping/mcs/export"
expect "d.sent" 5
expect "d.blocked" 1
f=$(ls "$DATA_DIR"/outbox/books/books/mcs/MCS-VOUCHERS-books-*.csv)
head -1 "$f" | grep -qx "cocd,coyr,bkcd,trdt,vono,crdr,accd,acname,amnt,refr,narration" || fail "MCS voucher file header"
grep -q "^01,2026,BANK,.*,P2,C,D001,D001,30000.00,INV-105," "$f" || { cat "$f"; fail "MCS receipt row"; }
grep -q "^01,2026,BANK,.*,P1,D,B001,Bank Account,10000.00,," "$f" || { cat "$f"; fail "MCS bank row with account code"; }
# Office Mart is paid in full in i2c; the voucher still carries its MCSCA account code, not the i2c name
grep -q "^01,2026,BANK,.*,PAY1,D,C002,C002,10000.00,OM-9," "$f" || { cat "$f"; fail "MCS payment row for a paid-up vendor"; }
# the reapplication is a journal: the party both sides, no bank row
grep -q "^01,2026,JRNL,.*,P4,D,D001,D001,5000.00,UTR-OLD," "$f" || { cat "$f"; fail "MCS journal row, On Account side"; }
grep -q "^01,2026,JRNL,.*,P4,C,D001,D001,5000.00,INV-101," "$f" || { cat "$f"; fail "MCS journal row, invoice side"; }
[ "$(grep -c ",P4,.*,B001," "$f")" = 0 ] || { cat "$f"; fail "MCS journal has a bank row"; }
grep -q ",P0," "$f" && { cat "$f"; fail "a posting before export_from was exported"; }
grep -q ",P3," "$f" && { cat "$f"; fail "a voucher with no account was written"; }
# a wrong password is a failed sync, recorded, not a crash
check 200 "${M[@]}" -X PUT -d '{"value":"wrong"}' "$base/t/books/secrets/mcs.db.password"
code=$(curl -sS -o "$tmp/body" -w '%{http_code}' "${O[@]}" -X POST -d '{}' "$base/t/books/bookkeeping/mcs/sync")
[ "$code" -ge 400 ] || fail "sync with a wrong password answered $code"
grep -q connector_failed "$tmp/body" || fail "wrong password not reported as a failed connector run"
check 200 "${V[@]}" "$base/t/books/bookkeeping"
expect "$C.syncs[0].status" failed

# sandbox books: a sample with planted differences is written, then reconciled (AP has one open bill: only the old bill is planted)
check 200 "${O[@]}" -X POST -d '{}' "$base/t/books/bookkeeping/tally-sample/sync"
test -f "$DATA_DIR/sandbox/books/books/tally-sample/ledgers.xml" || fail "sandbox sample not written"
check 200 "${V[@]}" "$base/t/books/bookkeeping"
S=$(book tally-sample)
expect "$S.mismatches.map(m=>m.side+':'+m.kind).sort().join()" "ap:missing_in_i2c,ar:amount_differs,ar:missing_in_books,ar:missing_in_i2c"
# no export_from: reconciling works, but nothing is exported, and the page says why
expect "$S.exports.ready" 0
expect "$S.exports.error.includes('needs export_from')" true
check 409 "${M[@]}" -X POST -d '{}' "$base/t/books/bookkeeping/tally-sample/preview"
grep -q "export_from" "$tmp/body" || fail "preview without export_from not refused"
check 409 "${M[@]}" -X POST -d '{}' "$base/t/books/bookkeeping/tally-sample/export"

# everything is in the audit log
for a in books.synced books.exported books.export_previewed connector.failed; do
  test "$(sql -Atc "SELECT count(*) > 0 FROM audit_log WHERE tenant_id='books' AND action='$a'")" = t || fail "no $a in the audit log"
done
echo "Bookkeeping test passed"
