package i2c.agents

/** Customer memory: facts about a customer that people decided once and every agent should reuse (a payer alias, how
  * they remit, that they are a strategic account, how they like to be contacted). A fact is suggested by an agent or a
  * person, approved by a second person, and versioned: a new value supersedes the old one, which stays for the
  * record. Agents read approved facts only, and the audit entry of each decision lists the facts it read. */
object Memory:
  val keys = List("payer_alias", "remit_style", "strategic_account", "contact_preference", "dispute_pattern", "legal_hold", "note")

  final case class Fact(id: Long, customer: String, key: String, value: String, version: Int, status: String, source: String,
                        suggestedBy: String, suggestedAt: String, decidedBy: Option[String]):
    def json: ujson.Obj = ujson.Obj("id" -> id, "customerId" -> customer, "key" -> key, "value" -> value, "version" -> version, "status" -> status,
      "source" -> source, "suggestedBy" -> suggestedBy, "suggestedAt" -> suggestedAt, "decidedBy" -> decidedBy.map(ujson.Str(_)).getOrElse(ujson.Null))

  private val cols = "id, customer_id, fact_key, value, version, status, source, suggested_by, to_char(suggested_at,'YYYY-MM-DD HH24:MI'), decided_by"
  private def fact(r: java.sql.ResultSet) = Fact(r.getLong(1), r.getString(2), r.getString(3), r.getString(4), r.getInt(5), r.getString(6),
    r.getString(7), r.getString(8), r.getString(9), Option(r.getString(10)))

  def approved(tenant: String, customer: String): List[Fact] =
    Platform.migrate()
    Db.use(db => Db.rows(db, s"SELECT $cols FROM memory_facts WHERE tenant_id=? AND customer_id=? AND status='approved' ORDER BY fact_key, version", tenant, customer)(fact))

  /** Collections stop for a customer under a legal hold: the tenant-wide switch in the policy, or an approved
    * legal_hold fact on the customer whose latest version says yes. Customer email and WhatsApp are suppressed. */
  def legalHold(tenant: String, customer: String): Boolean =
    Policy.get(tenant)("legal_hold").bool ||
      approved(tenant, customer).filter(_.key == "legal_hold").maxByOption(_.version).exists(f => Set("true", "yes", "on")(f.value.trim.toLowerCase))

  def legalHoldForInvoice(tenant: String, invoice: String): Boolean =
    Db.use(db => Db.rows(db, "SELECT customer_id FROM invoices WHERE tenant_id=? AND invoice_id=?", tenant, invoice)(_.getString(1))).headOption
      .exists(legalHold(tenant, _)) || Policy.get(tenant)("legal_hold").bool

  def list(tenant: String, customer: Option[String], status: Option[String]): List[Fact] =
    Platform.migrate()
    Db.use(db => Db.rows(db, s"SELECT $cols FROM memory_facts WHERE tenant_id=? AND (?::text IS NULL OR customer_id=?) AND (?::text IS NULL OR status=?) ORDER BY suggested_at DESC LIMIT 500",
      tenant, customer, customer, status, status)(fact))

  def suggest(tenant: String, customer: String, key: String, value: String, by: String, source: String): Fact =
    Platform.migrate()
    if !keys.contains(key) then throw ToolError("unknown_fact", s"fact key must be one of ${keys.mkString(", ")}")
    if value.trim.isEmpty || value.length > 500 then throw ToolError("invalid_value", "a fact value is 1 to 500 characters")
    if by.trim.length < 2 then throw ToolError("name_required", "say who is suggesting this fact")
    val known = Db.use(db => Db.rows(db, "SELECT 1 FROM customers WHERE tenant_id=? AND customer_id=?", tenant, customer)(_.getInt(1))).nonEmpty
    if !known then throw ToolError("unknown_customer", s"no customer $customer")
    val version = Db.use(db => Db.rows(db, "SELECT coalesce(max(version),0)+1 FROM memory_facts WHERE tenant_id=? AND customer_id=? AND fact_key=?", tenant, customer, key)(_.getInt(1))).head
    val id = Db.use(db => Db.rows(db, "INSERT INTO memory_facts(tenant_id, customer_id, fact_key, value, version, source, suggested_by) VALUES (?,?,?,?,?,?,?) RETURNING id",
      tenant, customer, key, value.trim, version, source, by.trim)(_.getLong(1))).head
    Audit.log(tenant, by.trim, "memory.suggested", customer, ujson.Obj("fact_id" -> id, "key" -> key, "version" -> version), None, Some(ujson.Str(value.trim)))
    list(tenant, Some(customer), None).find(_.id == id).get

  /** A second person approves or rejects. Approving supersedes the earlier approved version of the same key. */
  def decide(tenant: String, id: Long, by: String, approve: Boolean, ownerException: Boolean = false): Fact =
    val f = Db.use(db => Db.rows(db, s"SELECT $cols FROM memory_facts WHERE tenant_id=? AND id=?", tenant, id)(fact)).headOption
      .getOrElse(throw ToolError("not_found", s"no fact $id"))
    if f.status != "suggested" then throw ToolError("already_decided", s"fact $id is ${f.status}")
    if f.suggestedBy.equalsIgnoreCase(by.trim) && !ownerException then
      throw ToolError("segregation_of_duties", s"${f.suggestedBy} suggested this fact; a different person must approve it")
    Db.use { db =>
      if approve then
        Db.exec(db, "UPDATE memory_facts SET status='superseded' WHERE tenant_id=? AND customer_id=? AND fact_key=? AND status='approved'", tenant, f.customer, f.key)
      Db.exec(db, "UPDATE memory_facts SET status=?, decided_by=?, decided_at=now() WHERE id=?", if approve then "approved" else "rejected", by.trim, id)
    }
    Audit.log(tenant, by.trim, if approve then "memory.approved" else "memory.rejected", f.customer,
      ujson.Obj("fact_id" -> id, "key" -> f.key, "version" -> f.version, "owner_exception" -> f.suggestedBy.equalsIgnoreCase(by.trim)))
    list(tenant, Some(f.customer), None).find(_.id == id).get
