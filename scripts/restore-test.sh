#!/usr/bin/env bash
# Restore test (run it on a schedule): back up, restore into a scratch database, and check that the restore is
# complete and intact: same row count in every table, and every tenant's hash-chained audit trail verifies.
# Prints the recovery time it measured. Exit code 0 only if everything matches.
source "$(dirname "$0")/lib.sh"
export BACKUP_PASSPHRASE=${BACKUP_PASSPHRASE:-restore-test-$(date +%s)-$$}
DIR=$(mktemp -d); SCRATCH=i2c_restore_test
trap 'rm -rf "$DIR"; pgx psql -q -c "DROP DATABASE IF EXISTS $SCRATCH" postgres >/dev/null 2>&1 || true' EXIT
"$(dirname "$0")/backup.sh" "$DIR" >/dev/null
B=$(ls -d "$DIR"/i2c-*)
t0=$(date +%s)
"$(dirname "$0")/restore.sh" "$B" "$SCRATCH" "$DIR/data" >/dev/null
rto=$(( $(date +%s) - t0 ))
q='select string_agg(format($$%s=%s$$, c.relname, (xpath($$/row/n/text()$$, query_to_xml(format($$select count(*) as n from %I$$, c.relname), false, true, $$$$)))[1]::text), $$,$$ order by c.relname) from pg_class c join pg_namespace n on n.oid=c.relnamespace where n.nspname=$$public$$ and c.relkind=$$r$$'
src=$(pgx psql -Atc "$q" "$PGDATABASE"); dst=$(pgx psql -Atc "$q" "$SCRATCH")
fail=0
if [ "$src" != "$dst" ]; then
  echo "ROW COUNTS DIFFER"; diff <(tr ',' '\n' <<<"$src") <(tr ',' '\n' <<<"$dst") | head -20; fail=1
fi
tables=$(tr ',' '\n' <<<"$dst" | wc -l | tr -d ' ')
broken=$(pgx psql -Atc "select string_agg(t || ':' || v.broken_at, ',') from (select distinct tenant_id t from audit_log) x, lateral audit_verify(t) v where v.broken_at is not null" "$SCRATCH")
tenants=$(pgx psql -Atc "select count(distinct tenant_id) from audit_log" "$SCRATCH")
if [ -n "$broken" ]; then echo "AUDIT CHAIN BROKEN: $broken"; fail=1; fi
[ -f "$DIR/data/credentials/master.key" ] && { echo "master key leaked into the backup"; fail=1; }
if [ $fail = 0 ]; then
  echo "RESTORE TEST: PASS  ($tables tables match row for row, audit chain intact for $tenants tenant(s), restore took ${rto}s)"
else
  echo "RESTORE TEST: FAIL"; exit 1
fi
