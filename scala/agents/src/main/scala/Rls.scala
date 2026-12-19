package i2c.agents

/** Postgres row-level security: a second line of tenant isolation under the application's own tenant checks.
  *
  * Every table with a tenant_id column gets a `tenant_isolation` policy for the role `i2c_app`. A connection opened
  * while a tenant is in scope (`Db.withTenant`, set by the API for every /api/t/<tenant>/ request) switches to that
  * role and sets `app.tenant_id`, so a query that forgets its tenant filter, or names another tenant, sees and changes
  * nothing outside the tenant. Work that is not about one tenant (migrations, seeding, the webhook relay, audit
  * anchors) runs as the owning role, which policies do not restrict. The marketplace tables are shared between
  * tenants by design and are left out. */
object Rls:
  val role = "i2c_app"
  private val shared = Set("market_assets", "market_listings", "market_services")
  @volatile private var ready = false
  def active: Boolean = ready && !sys.env.get("I2C_RLS").contains("off")

  def enable(db: java.sql.Connection): Unit =
    require(!sys.env.get("I2C_RLS").contains("off"), "Tenant isolation is required")
    val st = db.createStatement()
    try
      st.execute(s"DO $$$$ BEGIN IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '$role') THEN CREATE ROLE $role NOLOGIN; END IF; END $$$$")
      st.execute(s"GRANT $role TO current_user")
      st.execute(s"GRANT USAGE ON SCHEMA public TO $role")
      st.execute(s"GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO $role")
      st.execute(s"REVOKE INSERT, UPDATE, DELETE ON eval_reports, module_payments FROM $role")
      st.execute(s"REVOKE UPDATE, DELETE ON record_originals FROM $role")
      st.execute(s"GRANT USAGE, SELECT, UPDATE ON ALL SEQUENCES IN SCHEMA public TO $role")
      st.execute(s"ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO $role")
      st.execute(s"ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT USAGE, SELECT, UPDATE ON SEQUENCES TO $role")
      val tables = Db.rows(db,
        """SELECT DISTINCT c.table_name FROM information_schema.columns c JOIN information_schema.tables t USING (table_schema, table_name)
           WHERE c.table_schema = 'public' AND c.column_name = 'tenant_id' AND t.table_type = 'BASE TABLE'""")(_.getString(1)).filterNot(shared)
      for t <- tables do
        st.execute(s"""ALTER TABLE "$t" ENABLE ROW LEVEL SECURITY""")
        val has = Db.rows(db, "SELECT 1 FROM pg_policies WHERE schemaname = 'public' AND tablename = ? AND policyname = 'tenant_isolation'", t)(_.getInt(1)).nonEmpty
        if !has then
          st.execute(s"""CREATE POLICY tenant_isolation ON "$t" TO $role USING (tenant_id = current_setting('app.tenant_id', true))
                         WITH CHECK (tenant_id = current_setting('app.tenant_id', true))""")
      // platform-wide connector secrets ('*') may be read, never written, from inside a tenant
      if tables.contains("secrets") && Db.rows(db, "SELECT 1 FROM pg_policies WHERE tablename = 'secrets' AND policyname = 'platform_read'")(_.getInt(1)).isEmpty then
        st.execute(s"CREATE POLICY platform_read ON secrets FOR SELECT TO $role USING (tenant_id = '*')")
      val roleCheck = Db.rows(db,"SELECT NOT rolsuper AND NOT rolbypassrls FROM pg_roles WHERE rolname=?",role)(_.getBoolean(1))
      require(roleCheck==List(true), "Tenant role must obey row security")
      require(uncovered().isEmpty, "Tenant tables missing RLS policies")
      ready = true
    catch case e: java.sql.SQLException =>
      throw new IllegalStateException("Cannot establish tenant isolation", e)
    finally st.close()

  /** Tables that hold tenant data but have no policy (for the governance report). */
  def uncovered(): List[String] = Db.use(db => Db.rows(db,
    """SELECT DISTINCT c.table_name FROM information_schema.columns c JOIN information_schema.tables t USING (table_schema, table_name)
       LEFT JOIN pg_policies p ON p.schemaname = 'public' AND p.tablename = c.table_name AND p.policyname = 'tenant_isolation'
       WHERE c.table_schema = 'public' AND c.column_name = 'tenant_id' AND t.table_type = 'BASE TABLE' AND (p.policyname IS NULL OR NOT (SELECT relrowsecurity FROM pg_class WHERE oid=to_regclass(format('public.%I', c.table_name)))) ORDER BY 1""")(_.getString(1)))
    .filterNot(shared)
