#!/usr/bin/env bash
# Restore a backup made by backup.sh into a database (default: a new database, so nothing is overwritten by accident).
#   scripts/restore.sh <backup-dir> [target-db] [data-dir]
# Restoring into the live database needs RESTORE_INTO_LIVE=yes, and the services should be stopped first.
source "$(dirname "$0")/lib.sh"
: "${BACKUP_PASSPHRASE:?set BACKUP_PASSPHRASE}"
B=${1:?backup dir}; TARGET=${2:-i2c_restored}; DATA_OUT=${3:-}
[ "$TARGET" = "$PGDATABASE" ] && [ "${RESTORE_INTO_LIVE:-}" != yes ] && { echo "refusing to restore over $PGDATABASE without RESTORE_INTO_LIVE=yes" >&2; exit 2; }
# integrity first: a backup whose files do not match the manifest is not restored
while read -r kind name sum; do
  [ "$kind" = sha256 ] || continue
  [ "$(sha "$B/$name")" = "$sum" ] || { echo "checksum mismatch: $name" >&2; exit 3; }
done < "$B/MANIFEST"
start=$(date +%s)
pgx psql -q -v ON_ERROR_STOP=1 -c "DROP DATABASE IF EXISTS \"$TARGET\"" -c "CREATE DATABASE \"$TARGET\"" postgres >/dev/null
openssl enc -d -aes-256-cbc -pbkdf2 -iter 200000 -pass env:BACKUP_PASSPHRASE -in "$B/db.dump.enc" | pgx pg_restore --no-owner -d "$TARGET"
if [ -n "$DATA_OUT" ] && [ -f "$B/data.tgz.enc" ]; then
  mkdir -p "$DATA_OUT"
  openssl enc -d -aes-256-cbc -pbkdf2 -iter 200000 -pass env:BACKUP_PASSPHRASE -in "$B/data.tgz.enc" | tar -C "$DATA_OUT" -xzf -
fi
echo "restored $B into database $TARGET in $(( $(date +%s) - start ))s"
