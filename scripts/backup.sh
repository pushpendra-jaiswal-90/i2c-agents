#!/usr/bin/env bash
# Backup: the database (pg_dump custom format) and the data folder (bank files, outbox, audit anchors, credentials),
# encrypted with a passphrase (BACKUP_PASSPHRASE, AES-256 via openssl, PBKDF2), with a manifest of SHA-256 sums.
#   scripts/backup.sh [out-dir]          default ./backups
# Keep backups off this machine (object storage with versioning and retention lock). The master key for the secrets
# store (I2C_MASTER_KEYS) is NOT in the backup: keep it in the key vault, or restored secrets cannot be opened.
source "$(dirname "$0")/lib.sh"
: "${BACKUP_PASSPHRASE:?set BACKUP_PASSPHRASE (12+ characters)}"
[ ${#BACKUP_PASSPHRASE} -ge 12 ] || { echo "BACKUP_PASSPHRASE is too short" >&2; exit 2; }
DATA=${I2C_DATA_DIR:-./data/i2c}
OUT=${1:-./backups}/i2c-$(date -u +%Y%m%dT%H%M%SZ)
mkdir -p "$OUT"; chmod 700 "$OUT"
start=$(date +%s)
pgx pg_dump -Fc --no-owner "$PGDATABASE" | openssl enc -aes-256-cbc -pbkdf2 -iter 200000 -salt -pass env:BACKUP_PASSPHRASE -out "$OUT/db.dump.enc"
if [ -d "$DATA" ]; then
  tar -C "$DATA" --exclude='./credentials/master.key' -czf - . | openssl enc -aes-256-cbc -pbkdf2 -iter 200000 -salt -pass env:BACKUP_PASSPHRASE -out "$OUT/data.tgz.enc"
fi
counts=$(pgx psql -Atc "select string_agg(relname||'='||n_live_tup, ',' order by relname) from pg_stat_user_tables" "$PGDATABASE" 2>/dev/null || true)
{
  echo "created_utc=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo "database=$PGDATABASE"
  for f in "$OUT"/*.enc; do echo "sha256 $(basename "$f") $(sha "$f")"; done
  echo "approx_rows=$counts"
} > "$OUT/MANIFEST"
echo "backup written to $OUT in $(( $(date +%s) - start ))s"
