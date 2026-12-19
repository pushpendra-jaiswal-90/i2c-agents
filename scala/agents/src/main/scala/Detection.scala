package i2c.agents

import java.security.MessageDigest

/** Payment detection: the tables behind it, the audit trail, the per-tenant auto mode, and "is this the same payment?".
  *
  * The tables are created here (idempotently, on start) rather than only in db/init.sql, because init.sql runs once on
  * an empty database and existing installations must pick them up too. */
object Schema:
  @volatile private var done = false

  def migrate(): Unit = if !done then synchronized {
    if !done then
      Db.use { db =>
        val st = db.createStatement()
        try
          st.execute("""
            CREATE TABLE IF NOT EXISTS ar_contacts (
              tenant_id text NOT NULL, customer_id text NOT NULL REFERENCES customers ON DELETE CASCADE,
              contact text NOT NULL, email text NOT NULL, phone text NOT NULL, whatsapp_ok boolean NOT NULL,
              PRIMARY KEY (tenant_id,customer_id));
            CREATE TABLE IF NOT EXISTS ar_reminders (
              id text PRIMARY KEY, tenant_id text NOT NULL, invoice_id text NOT NULL REFERENCES invoices ON DELETE CASCADE,
              actor text NOT NULL, created timestamptz NOT NULL DEFAULT now(), channel text NOT NULL,
              key_hash text UNIQUE NOT NULL, balance bigint NOT NULL, currency text NOT NULL, due date NOT NULL,
              expires timestamptz NOT NULL DEFAULT now()+interval '14 days',
              state text NOT NULL DEFAULT 'prepared', reply text, promised date, note text, responded timestamptz);
            CREATE INDEX IF NOT EXISTS ar_reminders_invoice ON ar_reminders(tenant_id,invoice_id,created DESC);
            CREATE INDEX IF NOT EXISTS ar_reminders_trail ON ar_reminders(tenant_id,created DESC);
            ALTER TABLE ar_reminders ADD COLUMN IF NOT EXISTS tone integer NOT NULL DEFAULT 0;
            ALTER TABLE ar_reminders ADD COLUMN IF NOT EXISTS sent_at timestamptz;
            CREATE TABLE IF NOT EXISTS reminder_reviews (
              invoice_id text PRIMARY KEY REFERENCES invoices ON DELETE CASCADE, tenant_id text NOT NULL,
              balance bigint NOT NULL, contacts integer NOT NULL, reviewer text NOT NULL, reason text NOT NULL,
              reviewed_at timestamptz NOT NULL DEFAULT now());
            CREATE TABLE IF NOT EXISTS personal_voices (
              tenant_id text NOT NULL REFERENCES tenants ON DELETE CASCADE, owner_id text NOT NULL,
              encrypted_sample text NOT NULL, consent_at timestamptz NOT NULL DEFAULT now(),
              PRIMARY KEY(tenant_id,owner_id));
            CREATE TABLE IF NOT EXISTS market_listings (
              id text PRIMARY KEY, tenant_id text NOT NULL, kind text NOT NULL CHECK(kind IN ('ar','ap','refinance')),
              invoice_id text REFERENCES invoices ON DELETE CASCADE, bill_id text REFERENCES bills ON DELETE CASCADE,
              balance bigint NOT NULL CHECK (balance > 0), currency text NOT NULL, due date NOT NULL,
              created_at timestamptz NOT NULL DEFAULT now(), selected text, withdrawn boolean NOT NULL DEFAULT false,
              CHECK ((kind='ar' AND invoice_id IS NOT NULL AND bill_id IS NULL)
                  OR (kind<>'ar' AND bill_id IS NOT NULL AND invoice_id IS NULL)));
            CREATE UNIQUE INDEX IF NOT EXISTS market_invoice ON market_listings(invoice_id) WHERE NOT withdrawn;
            CREATE UNIQUE INDEX IF NOT EXISTS market_bill ON market_listings(bill_id) WHERE NOT withdrawn;
            CREATE INDEX IF NOT EXISTS market_company ON market_listings(tenant_id, created_at DESC);
            CREATE TABLE IF NOT EXISTS market_offers (
              id text PRIMARY KEY, listing_id text NOT NULL REFERENCES market_listings ON DELETE CASCADE,
              funder text NOT NULL, key_hash text UNIQUE NOT NULL, expires timestamptz NOT NULL DEFAULT now() + interval '7 days',
              amount bigint CHECK (amount > 0), valid_through date, repayment date,
              CHECK ((amount IS NULL) = (valid_through IS NULL)));
            CREATE INDEX IF NOT EXISTS market_offer_listing ON market_offers(listing_id);
            CREATE TABLE IF NOT EXISTS market_services (
              id text PRIMARY KEY, tenant_id text NOT NULL REFERENCES tenants ON DELETE CASCADE,
              provider text NOT NULL, category text NOT NULL, contact text NOT NULL, pricing text NOT NULL,
              shortlisted boolean NOT NULL DEFAULT false, UNIQUE(tenant_id, provider, category));
            CREATE OR REPLACE VIEW market_assets AS
              SELECT i.tenant_id, 'ar'::text AS side, i.invoice_id AS ref, c.name AS party,
                i.currency, i.open_cents AS balance, i.due_date AS due, i.invoice_date AS issued
              FROM invoices i JOIN customers c USING (tenant_id, customer_id)
              WHERE i.open_cents>0 AND i.invoice_date<=current_date AND i.due_date>current_date
              UNION ALL
              SELECT b.tenant_id, 'ap', b.bill_id, v.name, b.currency, b.open_cents, b.due_date, b.bill_date
              FROM bills b JOIN vendors v USING (tenant_id, vendor_id)
              WHERE b.status='approved' AND v.bank_verified AND b.open_cents>0 AND b.bill_date<=current_date
                AND NOT EXISTS (SELECT 1 FROM payment_lines pl JOIN payments p USING(payment_id)
                  WHERE pl.bill_id=b.bill_id AND p.status IN ('proposed','released','accepted'));
            CREATE TABLE IF NOT EXISTS tenant_settings (
              tenant_id      text PRIMARY KEY,
              auto_post      boolean NOT NULL DEFAULT true,
              min_confidence numeric(4,3) NOT NULL DEFAULT 0.900 CHECK (min_confidence BETWEEN 0.5 AND 1.0),
              watch_inbox    boolean NOT NULL DEFAULT true,
              baselined_at   timestamptz,
              updated_by     text,
              updated_at     timestamptz NOT NULL DEFAULT now());
            CREATE TABLE IF NOT EXISTS intake_channels (
              tenant_id      text NOT NULL,
              channel_id     text NOT NULL,
              kind           text NOT NULL,            -- upi_psp | bank_api | swift | h2h_sftp | upload
              profile        text,                     -- event or CSV profile; null = detect
              signature      text NOT NULL DEFAULT 'i2c', -- i2c | razorpay | cashfree
              secret         text NOT NULL,
              enabled        boolean NOT NULL DEFAULT true,
              created_by     text NOT NULL,
              created_at     timestamptz NOT NULL DEFAULT now(),
              PRIMARY KEY (tenant_id, channel_id));
            CREATE TABLE IF NOT EXISTS intake_messages (
              id             bigserial PRIMARY KEY,
              tenant_id      text NOT NULL,
              channel_id     text NOT NULL,
              received_at    timestamptz NOT NULL DEFAULT now(),
              sha256         text NOT NULL,
              file_name      text,
              bytes          int NOT NULL,
              format         text,
              profile        text,
              status         text NOT NULL,            -- accepted | rejected | duplicate | baseline | no_payments
              payments       int NOT NULL DEFAULT 0,
              error          text,
              remote_addr    text);
            CREATE INDEX IF NOT EXISTS intake_messages_t ON intake_messages(tenant_id, received_at DESC);
            CREATE INDEX IF NOT EXISTS intake_messages_sha ON intake_messages(tenant_id, sha256);
            CREATE INDEX IF NOT EXISTS intake_messages_file ON intake_messages(tenant_id, file_name);
            CREATE TABLE IF NOT EXISTS detected_payments (
              tenant_id      text NOT NULL,
              payment_ref    text NOT NULL,
              currency       text NOT NULL,
              amount_cents   bigint NOT NULL,
              rail           text,
              utr            text,
              uetr           text,
              payer          text,
              first_channel  text NOT NULL,
              first_format   text,
              first_file     text,
              detected_at    timestamptz NOT NULL DEFAULT now(),
              sources        jsonb NOT NULL DEFAULT '[]',
              confirmed_by_statement boolean NOT NULL DEFAULT false,
              PRIMARY KEY (tenant_id, payment_ref));
            CREATE TABLE IF NOT EXISTS payment_keys (
              tenant_id      text NOT NULL,
              key            text NOT NULL,
              payment_ref    text NOT NULL,
              PRIMARY KEY (tenant_id, key));
            CREATE TABLE IF NOT EXISTS audit_log (
              id             bigserial PRIMARY KEY,
              at             timestamptz NOT NULL DEFAULT now(),
              tenant_id      text,
              actor          text NOT NULL,            -- a person's name, or agent:<id> / system:<part>
              action         text NOT NULL,
              subject        text,
              details        jsonb NOT NULL DEFAULT '{}',
              before         jsonb,
              after          jsonb);
            CREATE INDEX IF NOT EXISTS audit_log_t ON audit_log(tenant_id, at DESC);
            CREATE INDEX IF NOT EXISTS audit_log_subject ON audit_log(tenant_id, subject);
            -- append-only: rows can be added, never changed or deleted
            CREATE OR REPLACE FUNCTION audit_log_append_only() RETURNS trigger AS $$
              BEGIN RAISE EXCEPTION 'audit_log is append-only'; END $$ LANGUAGE plpgsql;
            DROP TRIGGER IF EXISTS audit_log_no_change ON audit_log;
            CREATE TRIGGER audit_log_no_change BEFORE UPDATE OR DELETE ON audit_log
              FOR EACH ROW EXECUTE FUNCTION audit_log_append_only();
            ALTER TABLE cases ADD COLUMN IF NOT EXISTS detected_via text;
          """)
        finally st.close()
      }
      done = true
  }

/** The audit trail: who did what, when, to which subject, with the values before and after. Append-only in the
  * database. Agents write as agent:<id>, background parts as system:<part>, people under their own name. */
object Audit:
  def log(tenant: String, actor: String, action: String, subject: String, details: ujson.Obj = ujson.Obj(),
          before: Option[ujson.Value] = None, after: Option[ujson.Value] = None): Unit =
    Schema.migrate()
    Db.use(db => Db.exec(db, "INSERT INTO audit_log(tenant_id, actor, action, subject, details, before, after) VALUES (?,?,?,?,?::jsonb,?::jsonb,?::jsonb)",
      tenant, actor, action, subject, details.render(), before.map(_.render()), after.map(_.render())))

/** Per-tenant auto mode. Payments are always detected and matched; with auto_post on, a match of an auto-post type at
  * or above min_confidence is posted without a person. Money above the gateway threshold still needs a named approver. */
final case class TenantSettings(autoPost: Boolean, minConfidence: Double, watchInbox: Boolean, updatedBy: Option[String], updatedAt: String):
  def json: ujson.Obj = ujson.Obj("auto_post" -> autoPost, "min_confidence" -> minConfidence, "watch_inbox" -> watchInbox)

object Settings:
  val default = TenantSettings(autoPost = true, minConfidence = Config.minConfidenceToPost, watchInbox = true, None, "")

  def get(tenant: String): TenantSettings =
    Schema.migrate()
    Db.use(db => Db.rows(db, "SELECT auto_post, min_confidence::float8, watch_inbox, updated_by, to_char(updated_at, 'YYYY-MM-DD HH24:MI') FROM tenant_settings WHERE tenant_id=?", tenant)(r =>
      TenantSettings(r.getBoolean(1), r.getDouble(2), r.getBoolean(3), Option(r.getString(4)), r.getString(5)))).headOption.getOrElse(default)

  /** Change one or more settings; the change and the values before and after go to the audit trail. */
  def set(tenant: String, autoPost: Option[Boolean], minConfidence: Option[Double], watchInbox: Option[Boolean], by: String): TenantSettings =
    minConfidence.foreach(c => if c < 0.5 || c > 1.0 then throw ToolError("invalid_threshold", "the confidence threshold must be between 0.50 and 1.00"))
    if by.trim.length < 2 then throw ToolError("name_required", "say who is changing the settings")
    val before = get(tenant)
    val after = before.copy(autoPost = autoPost.getOrElse(before.autoPost), minConfidence = minConfidence.getOrElse(before.minConfidence),
      watchInbox = watchInbox.getOrElse(before.watchInbox))
    Db.use(db => Db.exec(db,
      """INSERT INTO tenant_settings(tenant_id, auto_post, min_confidence, watch_inbox, updated_by, updated_at) VALUES (?,?,?,?,?, now())
         ON CONFLICT (tenant_id) DO UPDATE SET auto_post=EXCLUDED.auto_post, min_confidence=EXCLUDED.min_confidence,
           watch_inbox=EXCLUDED.watch_inbox, updated_by=EXCLUDED.updated_by, updated_at=now()""",
      tenant, after.autoPost, math.round(after.minConfidence * 1000) / 1000.0, after.watchInbox, by.trim))
    if after.json != before.json then
      Audit.log(tenant, by.trim, "settings.changed", "auto_mode", ujson.Obj(), Some(before.json), Some(after.json))
    get(tenant)

/** "Have we seen this payment before?" A payment can reach us more than once: a UPI webhook now and the bank
  * statement tonight, an MT103 and later the camt.053, an intraday camt.052 and the end-of-day statement. Each
  * sighting is reduced to keys (UTR, UETR, bank reference, each with currency and amount) and the first sighting's
  * reference stays the payment's id, so it is matched and posted once whichever source arrives first. */
object Detected:
  private val statementFormats = Set("camt.053", "camt.052", "mt940", "mt942", "bai2")

  def keys(item: ujson.Value): List[String] =
    val ccy = item("currency").str
    val amt = item("amount_cents").num.toLong
    def o(k: String) = item.obj.get(k).flatMap(_.strOpt).map(_.trim.toUpperCase).filter(_.nonEmpty)
    (List("ref" -> Some(item("bank_ref").str.trim.toUpperCase), "utr" -> o("utr"), "uetr" -> o("uetr")).collect {
      case (k, Some(v)) => s"$k:$v|$ccy|$amt"
    }).distinct

  enum Sighting:
    case New(ref: String)
    case Known(ref: String)            // the same reference again (e.g. a re-run): process as before
    case SameAs(ref: String)           // another source for a payment already detected under `ref`

  def register(tenant: String, item: ujson.Value, channel: String): Sighting =
    Schema.migrate()
    val ref = item("bank_ref").str
    val ks = keys(item)
    def o(k: String) = item.obj.get(k).flatMap(_.strOpt)
    val format = o("source_format").getOrElse("")
    val source = ujson.Obj("channel" -> channel, "format" -> format, "file" -> o("source_file").map(ujson.Str(_)).getOrElse(ujson.Null),
      "bank_ref" -> ref, "seen_at" -> java.time.Instant.now().toString.take(19))
    Db.use { db =>
      val existing = Db.rows(db, s"SELECT DISTINCT payment_ref FROM payment_keys WHERE tenant_id=? AND key IN (${ks.map(_ => "?").mkString(",")})",
        (tenant :: ks)*)(_.getString(1))
      existing.headOption match
        case None =>
          Db.exec(db, """INSERT INTO detected_payments(tenant_id, payment_ref, currency, amount_cents, rail, utr, uetr, payer, first_channel,
                           first_format, first_file, sources, confirmed_by_statement) VALUES (?,?,?,?,?,?,?,?,?,?,?,?::jsonb,?) ON CONFLICT DO NOTHING""",
            tenant, ref, item("currency").str, item("amount_cents").num.toLong, o("rail"), o("utr"), o("uetr"),
            o("counterparty_name").orElse(o("vpa")).orElse(o("customer_id")), channel, format, o("source_file"), ujson.Arr(source).render(),
            statementFormats.contains(format))
          ks.foreach(k => Db.exec(db, "INSERT INTO payment_keys(tenant_id, key, payment_ref) VALUES (?,?,?) ON CONFLICT DO NOTHING", tenant, k, ref))
          Sighting.New(ref)
        case Some(first) =>
          ks.foreach(k => Db.exec(db, "INSERT INTO payment_keys(tenant_id, key, payment_ref) VALUES (?,?,?) ON CONFLICT DO NOTHING", tenant, k, first))
          val seen = Db.rows(db, "SELECT sources::text FROM detected_payments WHERE tenant_id=? AND payment_ref=?", tenant, first)(r => ujson.read(r.getString(1)))
            .headOption.map(_.arr.exists(s => s("bank_ref").str == ref && s("format").strOpt.contains(format) && s("file") == source("file"))).getOrElse(false)
          if !seen then
            Db.exec(db, "UPDATE detected_payments SET sources = sources || ?::jsonb, confirmed_by_statement = confirmed_by_statement OR ? WHERE tenant_id=? AND payment_ref=?",
              ujson.Arr(source).render(), statementFormats.contains(format), tenant, first)
          if !seen then Audit.log(tenant, "system:detection", "payment.seen_again", first,
            ujson.Obj("also_as" -> ref, "format" -> format, "file" -> source("file"), "channel" -> channel,
              "confirmed_by_statement" -> statementFormats.contains(format), "processed_again" -> false))
          if first == ref then Sighting.Known(ref) else Sighting.SameAs(first)
    }

object Hashing:
  def sha256(b: Array[Byte]): String = MessageDigest.getInstance("SHA-256").digest(b).map("%02x".format(_)).mkString
