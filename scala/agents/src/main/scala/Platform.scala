package i2c.agents

import java.nio.charset.StandardCharsets.UTF_8
import java.security.{MessageDigest, SecureRandom}
import java.util.HexFormat

/** Platform tables added for the TOGAF target architecture: people and sessions, the per-tenant policy (autonomy
  * ladder, kill switches, period-end freeze, thresholds, model routes), maker-checker change requests, the
  * transactional outbox, model metering, customer memory, and the hash chain on the audit log.
  *
  * Forward-only and idempotent: every statement is CREATE ... IF NOT EXISTS or ADD COLUMN IF NOT EXISTS, and each
  * migration is recorded once in schema_migrations. */
object Platform:
  @volatile private var done = false

  private val migrations: List[(String, String)] = List(
    "2026-12-19-01-platform" -> """
      CREATE TABLE IF NOT EXISTS app_users (
        user_id        text PRIMARY KEY,                -- the sign-in name, lower case
        display_name   text NOT NULL,
        tenant_scope   text[] NOT NULL,                 -- tenant ids, or {*}
        role           text NOT NULL,
        password_hash  text NOT NULL,                   -- scrypt$N$r$p$salt$hash
        failed_logins  integer NOT NULL DEFAULT 0,
        locked_until   timestamptz,
        disabled       boolean NOT NULL DEFAULT false,
        created_by     text NOT NULL,
        created_at     timestamptz NOT NULL DEFAULT now(),
        last_login_at  timestamptz);
      CREATE TABLE IF NOT EXISTS app_sessions (
        token_hash     text PRIMARY KEY,                -- sha-256 of the bearer token; the token itself is never stored
        user_id        text NOT NULL REFERENCES app_users,
        created_at     timestamptz NOT NULL DEFAULT now(),
        expires_at     timestamptz NOT NULL,
        revoked        boolean NOT NULL DEFAULT false);
      CREATE TABLE IF NOT EXISTS tenant_policy (
        tenant_id      text PRIMARY KEY,
        policy         jsonb NOT NULL,
        version        integer NOT NULL DEFAULT 1,
        updated_by     text NOT NULL,
        updated_at     timestamptz NOT NULL DEFAULT now());
      CREATE TABLE IF NOT EXISTS change_requests (
        id             text PRIMARY KEY,
        tenant_id      text NOT NULL,
        kind           text NOT NULL,                   -- policy | refund | memory
        subject        text NOT NULL,
        payload        jsonb NOT NULL,
        before         jsonb,
        reason         text NOT NULL,
        proposed_by    text NOT NULL,
        proposed_at    timestamptz NOT NULL DEFAULT now(),
        status         text NOT NULL DEFAULT 'pending', -- pending | applied | rejected
        decided_by     text,
        decided_at     timestamptz,
        owner_exception boolean NOT NULL DEFAULT false);
      CREATE INDEX IF NOT EXISTS change_requests_open ON change_requests(tenant_id) WHERE status = 'pending';
      CREATE TABLE IF NOT EXISTS domain_events (
        id             bigserial PRIMARY KEY,
        tenant_id      text NOT NULL,
        type           text NOT NULL,
        subject        text,
        payload        jsonb NOT NULL,
        idempotency_key text UNIQUE,
        created_at     timestamptz NOT NULL DEFAULT now());
      CREATE TABLE IF NOT EXISTS webhook_subscriptions (
        id             text PRIMARY KEY,
        tenant_id      text NOT NULL,
        url            text NOT NULL,
        event_types    text[] NOT NULL,                 -- {*} for all
        secret         text NOT NULL,
        active         boolean NOT NULL DEFAULT true,
        created_by     text NOT NULL,
        created_at     timestamptz NOT NULL DEFAULT now());
      CREATE TABLE IF NOT EXISTS event_deliveries (
        event_id       bigint NOT NULL REFERENCES domain_events,
        subscription_id text NOT NULL REFERENCES webhook_subscriptions,
        status         text NOT NULL DEFAULT 'pending', -- pending | delivered | dead
        attempts       integer NOT NULL DEFAULT 0,
        next_at        timestamptz NOT NULL DEFAULT now(),
        last_status    integer,
        last_error     text,
        delivered_at   timestamptz,
        PRIMARY KEY (event_id, subscription_id));
      CREATE INDEX IF NOT EXISTS event_deliveries_due ON event_deliveries(next_at) WHERE status = 'pending';
      CREATE TABLE IF NOT EXISTS model_calls (
        id             bigserial PRIMARY KEY,
        at             timestamptz NOT NULL DEFAULT now(),
        tenant_id      text,
        task           text NOT NULL,
        provider       text NOT NULL,                   -- anthropic | local | template
        model          text,
        input_tokens   integer NOT NULL DEFAULT 0,
        output_tokens  integer NOT NULL DEFAULT 0,
        latency_ms     integer NOT NULL DEFAULT 0,
        outcome        text NOT NULL,                   -- ok | fallback | error | blocked_budget | blocked_provider | breaker_open
        redactions     integer NOT NULL DEFAULT 0);
      CREATE INDEX IF NOT EXISTS model_calls_t ON model_calls(tenant_id, at DESC);
      CREATE TABLE IF NOT EXISTS memory_facts (
        id             bigserial PRIMARY KEY,
        tenant_id      text NOT NULL,
        customer_id    text NOT NULL,
        fact_key       text NOT NULL,                   -- payer_alias | remit_style | strategic_account | contact_preference | note
        value          text NOT NULL,
        version        integer NOT NULL,
        status         text NOT NULL DEFAULT 'suggested', -- suggested | approved | rejected | superseded
        source         text NOT NULL,                   -- the decision or person that suggested it
        suggested_by   text NOT NULL,
        suggested_at   timestamptz NOT NULL DEFAULT now(),
        decided_by     text,
        decided_at     timestamptz);
      CREATE INDEX IF NOT EXISTS memory_facts_c ON memory_facts(tenant_id, customer_id, fact_key);
      CREATE TABLE IF NOT EXISTS schema_migrations (
        id             text PRIMARY KEY,
        applied_at     timestamptz NOT NULL DEFAULT now());
    """,
    // Hash chain: each audit row carries the hash of the previous row of the same tenant. Set by a trigger, so every
    // writer (Scala, SQL, other services) is chained, and verified by audit_verify(tenant).
    "2026-12-19-02-audit-chain" -> """
      ALTER TABLE audit_log ADD COLUMN IF NOT EXISTS prev_hash text;
      ALTER TABLE audit_log ADD COLUMN IF NOT EXISTS row_hash text;
      CREATE OR REPLACE FUNCTION audit_canonical(a audit_log) RETURNS text AS $$
        SELECT concat_ws('|', a.id::text, to_char(a.at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US'), coalesce(a.tenant_id,''),
          a.actor, a.action, coalesce(a.subject,''), a.details::text, coalesce(a.before::text,''), coalesce(a.after::text,''))
      $$ LANGUAGE sql IMMUTABLE;
      CREATE OR REPLACE FUNCTION audit_chain() RETURNS trigger AS $$
        DECLARE prev text;
        BEGIN
          PERFORM pg_advisory_xact_lock(hashtext('audit:' || coalesce(NEW.tenant_id, '')));
          SELECT row_hash INTO prev FROM audit_log WHERE tenant_id IS NOT DISTINCT FROM NEW.tenant_id AND row_hash IS NOT NULL
            ORDER BY id DESC LIMIT 1;
          NEW.at := date_trunc('microseconds', coalesce(NEW.at, now()));
          NEW.prev_hash := coalesce(prev, 'genesis');
          NEW.row_hash := encode(sha256(convert_to(NEW.prev_hash || '|' || audit_canonical(NEW), 'UTF8')), 'hex');
          RETURN NEW;
        END $$ LANGUAGE plpgsql;
      DROP TRIGGER IF EXISTS audit_log_chain ON audit_log;
      CREATE TRIGGER audit_log_chain BEFORE INSERT ON audit_log FOR EACH ROW EXECUTE FUNCTION audit_chain();
      -- first row whose chain is broken, or null when every hashed row of the tenant checks out
      CREATE OR REPLACE FUNCTION audit_verify(t text) RETURNS TABLE(checked bigint, broken_at bigint, head text) AS $$
        DECLARE r audit_log; prev text := null; n bigint := 0;
        BEGIN
          FOR r IN SELECT * FROM audit_log WHERE tenant_id IS NOT DISTINCT FROM t AND row_hash IS NOT NULL ORDER BY id LOOP
            IF prev IS NOT NULL AND r.prev_hash <> prev THEN checked := n; broken_at := r.id; head := prev; RETURN NEXT; RETURN; END IF;
            IF r.row_hash <> encode(sha256(convert_to(r.prev_hash || '|' || audit_canonical(r), 'UTF8')), 'hex') THEN
              checked := n; broken_at := r.id; head := prev; RETURN NEXT; RETURN; END IF;
            prev := r.row_hash; n := n + 1;
          END LOOP;
          checked := n; broken_at := null; head := prev; RETURN NEXT;
        END $$ LANGUAGE plpgsql;
    """,
    "2026-12-19-03-work" -> """
      ALTER TABLE cases ADD COLUMN IF NOT EXISTS controls jsonb;
      ALTER TABLE cases ADD COLUMN IF NOT EXISTS sampled boolean NOT NULL DEFAULT false;
      ALTER TABLE cases ADD COLUMN IF NOT EXISTS autonomy text;
      ALTER TABLE cases ADD COLUMN IF NOT EXISTS memory_read jsonb;
      ALTER TABLE deductions ADD COLUMN IF NOT EXISTS customer_id text;
      ALTER TABLE deductions ADD COLUMN IF NOT EXISTS category text;
      ALTER TABLE deductions ADD COLUMN IF NOT EXISTS validity text;           -- valid | invalid | unclear
      ALTER TABLE deductions ADD COLUMN IF NOT EXISTS recovery_score double precision;
      ALTER TABLE deductions ADD COLUMN IF NOT EXISTS research jsonb;
      ALTER TABLE deductions ADD COLUMN IF NOT EXISTS letter text;
      ALTER TABLE deductions ADD COLUMN IF NOT EXISTS decided_by text;
      ALTER TABLE deductions ADD COLUMN IF NOT EXISTS decided_at timestamptz;
      ALTER TABLE deductions ADD COLUMN IF NOT EXISTS note text;
      CREATE TABLE IF NOT EXISTS refund_requests (
        id             text PRIMARY KEY,
        tenant_id      text NOT NULL,
        payment_ref    text NOT NULL,
        customer_id    text,
        currency       text NOT NULL,
        amount_cents   bigint NOT NULL CHECK (amount_cents > 0),
        reason         text NOT NULL,
        status         text NOT NULL DEFAULT 'pending',  -- pending | approved | rejected
        requested_by   text NOT NULL,
        requested_at   timestamptz NOT NULL DEFAULT now(),
        decided_by     text,
        decided_at     timestamptz,
        owner_exception boolean NOT NULL DEFAULT false);
      CREATE TABLE IF NOT EXISTS on_account (
        id             bigserial PRIMARY KEY,
        tenant_id      text NOT NULL,
        payment_ref    text NOT NULL,
        customer_id    text,
        currency       text NOT NULL,
        amount_cents   bigint NOT NULL,                  -- positive: cash held; negative: re-applied or refunded
        kind           text NOT NULL,                    -- held | reapplied | refunded
        invoice_id     text,
        by_whom        text NOT NULL,
        at             timestamptz NOT NULL DEFAULT now());
      CREATE INDEX IF NOT EXISTS on_account_t ON on_account(tenant_id, payment_ref);
      CREATE TABLE IF NOT EXISTS invoice_checks (
        invoice_id     text PRIMARY KEY,
        tenant_id      text NOT NULL,
        status         text NOT NULL,                    -- draft | blocked | released
        defects        jsonb NOT NULL DEFAULT '[]',
        dispute_risk   double precision,
        override_reason text,
        checked_at     timestamptz NOT NULL DEFAULT now(),
        released_by    text,
        released_at    timestamptz);
      CREATE TABLE IF NOT EXISTS credit_actions (
        id             text PRIMARY KEY,
        tenant_id      text NOT NULL,
        customer_id    text NOT NULL,
        current_limit_cents bigint,
        proposed_limit_cents bigint NOT NULL,
        currency       text NOT NULL,
        memo           text NOT NULL,
        drivers        jsonb NOT NULL,
        status         text NOT NULL DEFAULT 'proposed', -- proposed | approved | rejected
        decided_by     text,
        decided_at     timestamptz,
        created_at     timestamptz NOT NULL DEFAULT now());
      CREATE TABLE IF NOT EXISTS pending_remittances (
        id             text PRIMARY KEY,
        tenant_id      text NOT NULL,
        source         text NOT NULL,                    -- pdf | email
        file_name      text NOT NULL,
        content_hash   text NOT NULL,
        text           text NOT NULL,
        payer          text,
        customer_id    text,
        payment_ref    text,
        total_cents    bigint,
        currency       text,
        lines          jsonb NOT NULL DEFAULT '[]',
        status         text NOT NULL,                    -- ready | needs_review | used | quarantined
        method         text NOT NULL,                    -- rules | model
        created_at     timestamptz NOT NULL DEFAULT now(),
        UNIQUE (tenant_id, content_hash));
      CREATE TABLE IF NOT EXISTS extraction_tasks (
        id             bigserial PRIMARY KEY,
        tenant_id      text NOT NULL,
        remittance_id  text NOT NULL REFERENCES pending_remittances,
        field          text NOT NULL,                    -- lines[0].invoice_id, total_cents, ...
        value          text,
        reason         text NOT NULL,
        status         text NOT NULL DEFAULT 'open',     -- open | corrected | accepted
        corrected      text,
        decided_by     text,
        decided_at     timestamptz);
      CREATE TABLE IF NOT EXISTS forecasts (
        id             text PRIMARY KEY,
        tenant_id      text NOT NULL,
        as_of          date NOT NULL,
        currency       text NOT NULL,
        result         jsonb NOT NULL,
        created_at     timestamptz NOT NULL DEFAULT now());
      CREATE TABLE IF NOT EXISTS eval_reports (
        id             text PRIMARY KEY,
        tenant_id      text,
        result         jsonb NOT NULL,
        passed         boolean NOT NULL,
        created_at     timestamptz NOT NULL DEFAULT now());
      ALTER TABLE tenants ADD COLUMN IF NOT EXISTS product text NOT NULL DEFAULT 'enterprise';   -- enterprise | practice
    """,
    "2026-12-19-04-practice" -> """
      CREATE TABLE IF NOT EXISTS practice_clients (
        client_id      text PRIMARY KEY,
        tenant_id      text NOT NULL,
        name           text NOT NULL,
        pan            text,
        gstin          text,
        email          text,
        phone          text,
        payer_names    text[] NOT NULL DEFAULT '{}',     -- learned from receipts the firm confirmed
        deducts_tds    boolean NOT NULL DEFAULT true,
        created_at     timestamptz NOT NULL DEFAULT now());
      CREATE TABLE IF NOT EXISTS practice_bills (
        bill_id        text PRIMARY KEY,
        tenant_id      text NOT NULL,
        client_id      text NOT NULL REFERENCES practice_clients,
        service        text NOT NULL,
        bill_date      date NOT NULL,
        due_date       date NOT NULL,
        fee_paise      bigint NOT NULL CHECK (fee_paise > 0),
        gst_paise      bigint NOT NULL,
        tds_expected_paise bigint NOT NULL,               -- 10% of the fee under section 194J
        received_paise bigint NOT NULL DEFAULT 0,
        tds_booked_paise bigint NOT NULL DEFAULT 0,
        written_off_paise bigint NOT NULL DEFAULT 0,
        status         text NOT NULL DEFAULT 'open');     -- open | paid | written_off
      CREATE TABLE IF NOT EXISTS practice_receipts (
        receipt_id     text PRIMARY KEY,
        tenant_id      text NOT NULL,
        value_date     date NOT NULL,
        amount_paise   bigint NOT NULL,
        narration      text NOT NULL,
        bank_ref       text,
        file_name      text,
        client_id      text,
        status         text NOT NULL,                     -- recorded | needs_review | advance | ignored
        reason         text,
        UNIQUE (tenant_id, bank_ref, value_date, amount_paise));
      CREATE TABLE IF NOT EXISTS practice_allocations (
        id             bigserial PRIMARY KEY,
        tenant_id      text NOT NULL,
        receipt_id     text REFERENCES practice_receipts,
        bill_id        text NOT NULL REFERENCES practice_bills,
        cash_paise     bigint NOT NULL,
        tds_paise      bigint NOT NULL,
        by_whom        text NOT NULL,
        at             timestamptz NOT NULL DEFAULT now());
      CREATE TABLE IF NOT EXISTS practice_reminders (
        id             bigserial PRIMARY KEY,
        tenant_id      text NOT NULL,
        client_id      text NOT NULL,
        bills          text[] NOT NULL,
        tone           text NOT NULL,
        text           text NOT NULL,
        copied_by      text NOT NULL,
        at             timestamptz NOT NULL DEFAULT now());
      CREATE TABLE IF NOT EXISTS practice_promises (
        id             bigserial PRIMARY KEY,
        tenant_id      text NOT NULL,
        client_id      text NOT NULL,
        promised_date  date NOT NULL,
        amount_paise   bigint NOT NULL,
        note           text,
        status         text NOT NULL DEFAULT 'open',      -- open | kept | broken
        by_whom        text NOT NULL,
        at             timestamptz NOT NULL DEFAULT now());
      CREATE TABLE IF NOT EXISTS practice_tds_credits (
        id             bigserial PRIMARY KEY,
        tenant_id      text NOT NULL,
        deductor_tan   text NOT NULL,
        deductor_name  text NOT NULL,
        client_id      text,
        section        text NOT NULL,
        quarter        text NOT NULL,                     -- FY2026-27 Q3
        transaction_date date NOT NULL,
        amount_paid_paise bigint NOT NULL,
        tds_paise      bigint NOT NULL,
        file_name      text NOT NULL,
        UNIQUE (tenant_id, deductor_tan, transaction_date, amount_paid_paise, tds_paise));
    """
    ,
    "2026-12-19-08-connectors" -> """
      CREATE TABLE IF NOT EXISTS connectors (
        tenant_id    text NOT NULL,
        connector_id text NOT NULL,
        kind         text NOT NULL,          -- bank_sftp | bank_api | sap_journal | whatsapp | email | credit_bureau
        mode         text NOT NULL DEFAULT 'sandbox',   -- sandbox | live
        config       jsonb NOT NULL DEFAULT '{}',
        enabled      boolean NOT NULL DEFAULT true,
        last_run_at  timestamptz,
        last_result  text,
        failures     integer NOT NULL DEFAULT 0,
        created_by   text NOT NULL,
        PRIMARY KEY (tenant_id, connector_id));
      CREATE TABLE IF NOT EXISTS connector_files (
        tenant_id    text NOT NULL,
        connector_id text NOT NULL,
        direction    text NOT NULL,          -- in | out
        name         text NOT NULL,
        sha256       text NOT NULL,
        bytes        integer NOT NULL,
        at           timestamptz NOT NULL DEFAULT now(),
        PRIMARY KEY (tenant_id, connector_id, direction, sha256));
      CREATE TABLE IF NOT EXISTS outbound_messages (
        message_id   text PRIMARY KEY,
        tenant_id    text NOT NULL,
        channel      text NOT NULL,          -- whatsapp | email
        customer_id  text,
        recipient    text NOT NULL,
        body_sha256  text NOT NULL,
        mode         text NOT NULL,
        status       text NOT NULL,          -- sent | sandbox | suppressed_legal_hold | failed
        provider_id  text,
        detail       text,
        at           timestamptz NOT NULL DEFAULT now());
      CREATE TABLE IF NOT EXISTS bureau_reports (
        tenant_id    text NOT NULL,
        customer_id  text NOT NULL,
        bureau       text NOT NULL,
        report_date  date NOT NULL,
        score        integer NOT NULL,
        rating       text,
        defaults_12m integer NOT NULL DEFAULT 0,
        file_name    text NOT NULL,
        loaded_at    timestamptz NOT NULL DEFAULT now(),
        PRIMARY KEY (tenant_id, customer_id, bureau, report_date));
    """,
    "2026-12-19-07-identity" -> """
      ALTER TABLE app_users ADD COLUMN IF NOT EXISTS email text;
      ALTER TABLE app_users ADD COLUMN IF NOT EXISTS external_issuer text;
      ALTER TABLE app_users ADD COLUMN IF NOT EXISTS external_subject text;
      ALTER TABLE app_users ADD COLUMN IF NOT EXISTS scim_id text;
      ALTER TABLE app_users ADD COLUMN IF NOT EXISTS scim_external_id text;
      CREATE UNIQUE INDEX IF NOT EXISTS app_users_external ON app_users(external_issuer, external_subject) WHERE external_subject IS NOT NULL;
      CREATE UNIQUE INDEX IF NOT EXISTS app_users_email ON app_users(lower(email)) WHERE email IS NOT NULL;
      CREATE UNIQUE INDEX IF NOT EXISTS app_users_scim ON app_users(scim_id) WHERE scim_id IS NOT NULL;
    """,
    "2026-12-19-06-secrets" -> """
      CREATE TABLE IF NOT EXISTS secrets (
        tenant_id    text NOT NULL,                    -- '*' for platform-wide secrets
        name         text NOT NULL,
        key_version  text NOT NULL,
        nonce        bytea NOT NULL,
        ciphertext   bytea NOT NULL,
        created_by   text NOT NULL,
        created_at   timestamptz NOT NULL DEFAULT now(),
        rotated_at   timestamptz,
        last_read_at timestamptz,
        PRIMARY KEY (tenant_id, name));
    """,
    "2026-12-19-05-reasoning" -> """
      ALTER TABLE cases ADD COLUMN IF NOT EXISTS investigation jsonb;
      CREATE TABLE IF NOT EXISTS inbound_replies (
        reply_id       text PRIMARY KEY,
        tenant_id      text NOT NULL,
        received_at    timestamptz NOT NULL DEFAULT now(),
        sender         text NOT NULL,
        subject        text NOT NULL DEFAULT '',
        body_sha256    text NOT NULL,
        customer_id    text,
        invoice_ids    text[] NOT NULL DEFAULT '{}',
        intent         text NOT NULL,                     -- promise | paid | dispute | question | out_of_office | other
        promised_date  date,
        amount_cents   bigint,
        payment_ref    text,
        reason         text,
        confidence     double precision NOT NULL,
        read_by        text NOT NULL,                     -- rules | anthropic | local
        flags          text[] NOT NULL DEFAULT '{}',
        status         text NOT NULL,                     -- applied | needs_review | ignored
        decided_by     text,
        UNIQUE (tenant_id, body_sha256));
    """,
    "2026-12-19-record-originals" -> """
      CREATE TABLE IF NOT EXISTS record_originals (
        tenant_id text NOT NULL REFERENCES tenants, kind text NOT NULL, record_id text NOT NULL,
        sha256 text NOT NULL, filename text NOT NULL, content bytea NOT NULL,
        added_by text NOT NULL, added_at timestamptz NOT NULL DEFAULT now(),
        PRIMARY KEY(tenant_id,kind,record_id,sha256),
        CHECK(octet_length(content) BETWEEN 1 AND 5242880));
    """,
    "2026-12-19-paid-modules" -> """
      CREATE TABLE IF NOT EXISTS module_payments (
        product text NOT NULL CHECK (product IN ('ar','ap')),
        payment_ref text NOT NULL,
        starts_at timestamptz NOT NULL,
        ends_at timestamptz NOT NULL CHECK (ends_at>starts_at),
        recorded_at timestamptz NOT NULL DEFAULT now(),
        revoked_at timestamptz,
        PRIMARY KEY (product,payment_ref));
      ALTER TABLE practice_reminders ADD COLUMN IF NOT EXISTS sent boolean NOT NULL DEFAULT false;
    """,
    // bookkeeping connectors (Tally, MCSCA): the books' snapshot, each sync, and every voucher sent to the books
    "2026-12-31-books" -> """
      CREATE TABLE IF NOT EXISTS book_parties (
        tenant_id     text NOT NULL,
        connector_id  text NOT NULL,
        side          text NOT NULL CHECK (side IN ('ar','ap')),
        party_key     text NOT NULL,            -- Tally ledger name, MCSCA account code
        name          text NOT NULL,
        gstin         text,
        balance_cents bigint NOT NULL,          -- owed to us (ar) or by us (ap)
        PRIMARY KEY (tenant_id, connector_id, side, party_key));
      CREATE TABLE IF NOT EXISTS book_bills (
        tenant_id     text NOT NULL,
        connector_id  text NOT NULL,
        side          text NOT NULL CHECK (side IN ('ar','ap')),
        party_key     text NOT NULL,
        bill_ref      text NOT NULL,
        bill_date     date,
        due_date      date,
        amount_cents  bigint NOT NULL,
        open_cents    bigint NOT NULL,
        PRIMARY KEY (tenant_id, connector_id, side, party_key, bill_ref));
      CREATE TABLE IF NOT EXISTS book_syncs (
        id            bigserial PRIMARY KEY,
        tenant_id     text NOT NULL,
        connector_id  text NOT NULL,
        kind          text NOT NULL,
        mode          text NOT NULL,
        started_at    timestamptz NOT NULL,
        finished_at   timestamptz NOT NULL DEFAULT now(),
        status        text NOT NULL,            -- ok | failed
        parties       integer NOT NULL DEFAULT 0,
        bills         integer NOT NULL DEFAULT 0,
        ar_difference_cents bigint NOT NULL DEFAULT 0,
        ap_difference_cents bigint NOT NULL DEFAULT 0,
        mismatches    integer NOT NULL DEFAULT 0,
        detail        text,
        by_actor      text NOT NULL);
      CREATE INDEX IF NOT EXISTS book_syncs_recent ON book_syncs (tenant_id, connector_id, id DESC);
      CREATE TABLE IF NOT EXISTS book_vouchers (
        tenant_id     text NOT NULL,
        connector_id  text NOT NULL,
        side          text NOT NULL CHECK (side IN ('ar','ap')),
        source_id     text NOT NULL,            -- posting_id (ar) or payment_id (ap)
        voucher_type  text NOT NULL,            -- Receipt | Payment
        voucher_no    text NOT NULL,
        voucher_date  date NOT NULL,
        party         text NOT NULL,
        amount_cents  bigint NOT NULL,
        currency      text NOT NULL,
        status        text NOT NULL,            -- sent (Tally accepted it) | file (written for import) | failed
        detail        text,
        by_actor      text NOT NULL,
        at            timestamptz NOT NULL DEFAULT now(),
        PRIMARY KEY (tenant_id, connector_id, side, source_id));
    """
  )

  def migrate(): Unit = if !done then synchronized {
    if !done then
      Schema.migrate() // audit_log and the detection tables first
      Db.use { db =>
        val st = db.createStatement()
        try
          st.execute("CREATE TABLE IF NOT EXISTS schema_migrations (id text PRIMARY KEY, applied_at timestamptz NOT NULL DEFAULT now())")
          // one migration at a time across processes
          st.execute("SELECT pg_advisory_lock(hashtext('i2c-platform-migrations'))")
          try
            for (id, sql) <- migrations do
              val applied = Db.rows(db, "SELECT 1 FROM schema_migrations WHERE id=?", id)(_.getInt(1)).nonEmpty
              if !applied then
                st.execute(sql)
                Db.exec(db, "INSERT INTO schema_migrations(id) VALUES (?) ON CONFLICT DO NOTHING", id)
            PaymentRequests.migrate()
            Rls.enable(db)
          finally st.execute("SELECT pg_advisory_unlock(hashtext('i2c-platform-migrations'))")
        finally st.close()
      }
      done = true
  }

  def applied(): List[(String, String)] =
    migrate()
    Db.use(db => Db.rows(db, "SELECT id, to_char(applied_at, 'YYYY-MM-DD HH24:MI') FROM schema_migrations ORDER BY id")(r => (r.getString(1), r.getString(2))))

  private val rnd = SecureRandom()
  def randomToken(bytes: Int = 32): String =
    val b = new Array[Byte](bytes); rnd.nextBytes(b)
    java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(b)
  def sha256(s: String): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(UTF_8)))
  def hmacHex(secret: String, body: String): String =
    val mac = javax.crypto.Mac.getInstance("HmacSHA256")
    mac.init(javax.crypto.spec.SecretKeySpec(secret.getBytes(UTF_8), "HmacSHA256"))
    HexFormat.of().formatHex(mac.doFinal(body.getBytes(UTF_8)))

/** Domain events written to the outbox. A relay in the API delivers them to webhook subscribers, signed, with retries
  * and a dead-letter state; the ERP journal export and the email relay read the same table. */
object Outbox:
  def emit(tenant: String, kind: String, subject: String, payload: ujson.Obj, key: Option[String] = None): Unit =
    Platform.migrate()
    Db.use(db => Db.exec(db,
      "INSERT INTO domain_events(tenant_id, type, subject, payload, idempotency_key) VALUES (?,?,?,?::jsonb,?) ON CONFLICT (idempotency_key) DO NOTHING",
      tenant, kind, subject, payload.render(), key))

  def emitIn(db: java.sql.Connection, tenant: String, kind: String, subject: String, payload: ujson.Obj, key: Option[String] = None): Unit =
    Db.exec(db,
      "INSERT INTO domain_events(tenant_id, type, subject, payload, idempotency_key) VALUES (?,?,?,?::jsonb,?) ON CONFLICT (idempotency_key) DO NOTHING",
      tenant, kind, subject, payload.render(), key)
