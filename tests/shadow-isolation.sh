#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
bash scripts/shadow-preview.sh exec -T postgres psql -U i2c -d i2c -v ON_ERROR_STOP=1 <<'SQL'
BEGIN;
SET LOCAL ROLE i2c_app;
SELECT set_config('app.tenant_id','acme-in',true);
DO $check$
BEGIN
  IF NOT EXISTS (SELECT FROM invoices WHERE tenant_id='acme-in')
    OR EXISTS (SELECT FROM invoices WHERE tenant_id<>'acme-in')
    OR EXISTS (SELECT FROM cases WHERE tenant_id<>'acme-in')
    OR has_table_privilege('module_payments','INSERT,UPDATE,DELETE')
    OR has_table_privilege('eval_reports','INSERT,UPDATE,DELETE')
  THEN RAISE EXCEPTION 'Unexpected access for tenant role';
  END IF;
  BEGIN
    INSERT INTO customers(customer_id,tenant_id,name) VALUES ('shadow-cross-test','acme-us','Isolation test');
    RAISE EXCEPTION 'Cross-company insert unexpectedly allowed';
  EXCEPTION WHEN insufficient_privilege THEN NULL;
  END;
END $check$;
ROLLBACK;
SQL
echo 'Tenant isolation checks passed'
