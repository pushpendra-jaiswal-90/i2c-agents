# Shared by the backup scripts. Postgres tools run locally (PGHOST etc. set, as in CI and the cloud) or inside the
# compose postgres container (I2C_DOCKER=1, the default when docker compose is running the stack).
set -euo pipefail
PGUSER=${PGUSER:-i2c}; PGDATABASE=${PGDATABASE:-i2c}; export PGUSER PGDATABASE
if [ -z "${I2C_DOCKER:-}" ]; then
  if [ -z "${PGHOST:-}" ] && command -v docker >/dev/null && docker compose ps postgres --status running -q 2>/dev/null | grep -q .; then I2C_DOCKER=1; else I2C_DOCKER=0; fi
fi
pgx() { # run a postgres client tool: pgx pg_dump ARGS...
  if [ "$I2C_DOCKER" = 1 ]; then docker compose exec -T -e PGPASSWORD="${PGPASSWORD:-i2c}" postgres "$@"; else "$@"; fi
}
sha() { if command -v sha256sum >/dev/null; then sha256sum "$1" | cut -d' ' -f1; else shasum -a 256 "$1" | cut -d' ' -f1; fi; }
