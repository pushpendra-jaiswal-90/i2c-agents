#!/bin/bash
# Synthetic only. Fixed isolated project, named DB volume and loopback port.
set -euo pipefail
cd "$(dirname "$0")/.."
umask 077
dir=data/i2cshadow
mkdir -p "$dir/files"
if [[ ! -f "$dir/runtime.env" ]]; then
  printf 'I2C_DB_PASSWORD=%s\nI2C_KEY=%s\nI2C_DEMO=true\nI2C_PORT=3012\nI2C_DATA_DIR=./data/i2cshadow/files\n' "$(openssl rand -hex 32)" "$(openssl rand -hex 32)" >"$dir/runtime.env"
fi
sed 's@image: i2c/@image: i2cshadow/@g' docker-compose.yml >"$dir/compose.yml"
cat >"$dir/db.yml" <<'DB'
services:
  postgres:
    volumes:
      - pg:/var/lib/postgresql/data
volumes:
  pg:
DB
compose() {
  env -i HOME="$HOME" PATH="$PATH" docker compose --project-directory "$PWD" --env-file "$dir/runtime.env" -p i2cshadow -f "$dir/compose.yml" -f "$dir/db.yml" "$@"
}
case "${1:-up}" in
  stop|ps|logs|exec) compose "$@"; exit ;;
  up) compose build api web scoring ;;
  prepared) ;;
  *) exit 2 ;;
esac
compose up -d --wait postgres
if [[ $(compose exec -T postgres psql -U i2c -d i2c -Atc 'SELECT count(*) FROM tenants') == 0 ]]; then
  compose run --rm --no-deps seed
else
  compose run --rm --no-deps seed migrate
fi
compose exec -T postgres psql -v ON_ERROR_STOP=1 -U i2c -d i2c <<'SQL'
INSERT INTO tenant_policy(tenant_id,policy,updated_by)
 SELECT tenant_id,'{"autonomy":{"cash_application":"shadow"}}','shadow-preview' FROM tenants
 ON CONFLICT(tenant_id) DO UPDATE SET policy=tenant_policy.policy || excluded.policy;
INSERT INTO module_payments(product,payment_ref,starts_at,ends_at)
 SELECT p,'synthetic-preview',now(),now()+interval '7 days' FROM unnest(ARRAY['ar','ap']) p
 ON CONFLICT(product,payment_ref) DO UPDATE SET ends_at=excluded.ends_at;
SQL
compose up -d --wait web
curl -fsS http://127.0.0.1:3012/api/health
compose images --format json > "$dir/images.json"
printf '\nPreview available at http://localhost:3012\n'
