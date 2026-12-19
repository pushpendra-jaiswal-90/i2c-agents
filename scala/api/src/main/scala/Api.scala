package i2c.server

import i2c.agents.{BankSim, CashApp, Config, Db, Invoicing, Mcp, Payables, ToolError}
import i2c.api.*
import jakarta.servlet.http.{HttpServlet, HttpServletRequest, HttpServletResponse}
import org.eclipse.jetty.ee10.servlet.{ServletContextHandler, ServletHolder}
import org.eclipse.jetty.server.Server
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.sql.ResultSet
import java.util.concurrent.ConcurrentHashMap
import upickle.default.{ReadWriter, read, write}

/** HTTP API for the web UI.
  *
  * Reads come straight from Postgres (read-only queries, always filtered by tenant). Anything that changes the books runs
  * the same agent code as the command line, so it goes through the MCP gateway with its tool scopes, tenant checks and
  * approval gates. The one exception is onboarding (see [[Onboard]]): setting up a new company's master data and opening
  * balances is written directly, after the same row checks the browser runs, and never changes an existing balance.
  *
  * Workspace keys identify operators. Admin and signed intake use separate credentials. */
object Api:
  final case class HttpError(status: Int, code: String, message: String) extends Exception(message)

  val startedAt: String = java.time.Instant.now().toString.take(19).replace('T', ' ')
  private val locks = ConcurrentHashMap[String, Object]()
  /** One agent action per tenant at a time, so two clicks never race on the same receipts or run. */
  private[server] def exclusive[T](tenant: String)(f: => T): T = locks.computeIfAbsent(tenant, _ => new Object).synchronized {
    // a session-level advisory lock held on its own connection for the duration of the action
    val c = Db.conn()
    try
      val st = c.prepareStatement("SELECT pg_advisory_lock(hashtext(?))"); st.setString(1, "tenant-action:" + tenant); st.execute(); st.close()
      f
    finally
      try { val u = c.prepareStatement("SELECT pg_advisory_unlock(hashtext(?))"); u.setString(1, "tenant-action:" + tenant); u.execute(); u.close() } finally c.close()
  }

  /** Run an agent action and hand back what it printed. */
  private[server] def action(tenant: String)(f: => Unit): ActionResult = exclusive(tenant) {
    val buf = java.io.ByteArrayOutputStream()
    val out = java.io.PrintStream(buf, true, UTF_8)
    val error =
      try { Console.withOut(out)(f); None }
      catch
        case e: ToolError => Some(s"${e.code}: ${e.message}")
        case e: RuntimeException => Some(String.valueOf(e.getMessage))
    out.flush()
    ActionResult(error.isEmpty, buf.toString(UTF_8).linesIterator.filter(_.nonEmpty).toList, error)
  }

  // ---------- helpers ----------
  private def opt(rs: ResultSet, i: Int): Option[String] = Option(rs.getString(i))
  private def rows[T](sql: String, params: Any*)(f: ResultSet => T): List[T] = Db.use(c => Db.rows(c, sql, params*)(f))
  private def amounts(sql: String, tenant: String): List[Amount] = rows(sql, tenant)(r => Amount(r.getString(1), r.getLong(2)))
  private def counts(sql: String, tenant: String): List[StatusCount] = rows(sql, tenant)(r => StatusCount(r.getString(1), r.getInt(2)))
  private def inbox(tenant: String): Path = Path.of(Config.dataDir, "inbox", tenant)

  def tenants(): List[Tenant] =
    rows("SELECT tenant_id, name, country, base_currency, gstin, product FROM tenants ORDER BY tenant_id")(r =>
      Tenant(r.getString(1), r.getString(2), r.getString(3), r.getString(4), opt(r, 5), r.getString(6)))

  def tenant(id: String): Tenant = tenants().find(_.id == id).getOrElse(throw HttpError(404, "unknown_tenant", s"no tenant $id"))

  def summary(t: String): Summary = Summary(
    tenant(t),
    counts("SELECT status, count(*) FROM cases WHERE tenant_id=? GROUP BY 1 ORDER BY 1", t),
    amounts("SELECT currency, sum(amount_cents) FROM cases WHERE tenant_id=? GROUP BY 1 ORDER BY 1", t),
    amounts("SELECT currency, sum(open_cents) FROM invoices WHERE tenant_id=? AND open_cents > 0 GROUP BY 1 ORDER BY 1", t),
    amounts("SELECT i.currency, sum(x.amount_cents) FROM tds_receivable x JOIN invoices i USING (invoice_id) WHERE x.tenant_id=? GROUP BY 1 ORDER BY 1", t),
    amounts("SELECT i.currency, sum(d.amount_cents) FROM deductions d JOIN invoices i USING (invoice_id) WHERE d.tenant_id=? AND d.status='open' GROUP BY 1 ORDER BY 1", t),
    rows("SELECT count(*) FROM bills WHERE tenant_id=? AND status <> 'paid' AND open_cents > 0", t)(_.getInt(1)).head,
    amounts("SELECT currency, sum(open_cents) FROM bills WHERE tenant_id=? AND status <> 'paid' GROUP BY 1 ORDER BY 1", t),
    counts("SELECT status, count(*) FROM payment_runs WHERE tenant_id=? GROUP BY 1 ORDER BY 1", t),
    amounts("SELECT b.currency, sum(x.amount_cents) FROM tds_payable x JOIN bills b USING (bill_id) WHERE x.tenant_id=? GROUP BY 1 ORDER BY 1", t),
    Option(inbox(t).toFile.listFiles()).map(_.count(_.isFile)).getOrElse(0),
    rows("SELECT count(*) FROM customers WHERE tenant_id=?", t)(_.getInt(1)).head)

  private val caseCols = "case_id, payment_ref, customer_id, currency, amount_cents, rail, source_format, status, coalesce(exception_type,''), coalesce(confidence,0), to_char(updated_at, 'YYYY-MM-DD HH24:MI')"
  private def caseRow(r: ResultSet) = CaseRow(r.getString(1), r.getString(2), opt(r, 3), r.getString(4), r.getLong(5), opt(r, 6), opt(r, 7),
    r.getString(8), r.getString(9), r.getDouble(10), r.getString(11))

  def cases(t: String): List[CaseRow] =
    rows(s"SELECT $caseCols FROM cases WHERE tenant_id=? ORDER BY CASE status WHEN 'awaiting_approval' THEN 0 WHEN 'needs_review' THEN 1 ELSE 2 END, payment_ref", t)(caseRow)

  def caseDetail(t: String, id: String): CaseDetail =
    val found = rows(s"SELECT $caseCols, match::text, coalesce(explanation,'') FROM cases WHERE tenant_id=? AND case_id=?", t, id)(r => (caseRow(r), ujson.read(r.getString(12)), r.getString(13)))
    val (row, m, explanation) = found.headOption.getOrElse(throw HttpError(404, "unknown_case", s"no case $id for $t"))
    def long(v: ujson.Value, k: String) = v.obj.get(k).filter(_ != ujson.Null).map(_.num.toLong).getOrElse(0L)
    val apps = m.obj.get("applications").map(_.arr.toList).getOrElse(Nil).map { a =>
      Application(a("invoice_id").str, long(a, "applied_cents"), long(a, "deduction_cents"), a.obj.get("reason_code").flatMap(_.strOpt),
        a.obj.get("match_method").flatMap(_.strOpt).getOrElse(""), long(a, "bank_charges_cents"),
        a.obj.get("adjustments").map(_.arr.toList).getOrElse(Nil).map(j => Adjustment(j("reason_code").str, long(j, "amount_cents"))))
    }
    val approvals = rows("SELECT approver, currency, amount_cents, to_char(created_at, 'YYYY-MM-DD HH24:MI') FROM approvals WHERE subject=? ORDER BY created_at", id)(r =>
      Approval(r.getString(1), r.getString(2), r.getLong(3), r.getString(4)))
    CaseDetail(row, apps, long(m, "unapplied_cents"), m.obj.get("notes").map(_.arr.map(_.str).toList).getOrElse(Nil), explanation, approvals)

  private val invoiceCols = """i.invoice_id, i.customer_id, c.name, i.currency, i.amount_cents, i.open_cents, i.invoice_date::text, i.due_date::text,
                                 EXISTS (SELECT 1 FROM invoice_lines l WHERE l.invoice_id = i.invoice_id)"""
  private def invoiceRow(r: ResultSet) =
    InvoiceRow(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getLong(5), r.getLong(6), r.getString(7), r.getString(8), r.getBoolean(9))

  /** Newest first, at most `limit` (default 200, up to 1,000). `status` is open | overdue | paid; `q` matches invoice id,
    * customer id or name. A tenant can have hundreds of thousands of invoices, so the page never loads them all. */
  def invoices(t: String, q: Map[String, String] = Map.empty): List[InvoiceRow] =
    val where = List.newBuilder[String]; val ps = List.newBuilder[Any]; ps += t
    q.get("status") match
      case Some("open") => where += "i.open_cents > 0"
      case Some("overdue") => where += "i.open_cents > 0 AND i.due_date < current_date"
      case Some("paid") => where += "i.open_cents = 0"
      case _ => ()
    q.get("q").map(_.trim).filter(_.nonEmpty).foreach { s =>
      where += "(i.invoice_id ILIKE ? OR i.customer_id ILIKE ? OR c.name ILIKE ?)"; val p = s"%${s.replace("%", "")}%"; ps += p; ps += p; ps += p
    }
    val limit = q.get("limit").flatMap(_.toIntOption).filter(n => n > 0 && n <= 1000).getOrElse(200)
    val w = where.result().map(" AND " + _).mkString
    rows(s"SELECT $invoiceCols FROM invoices i JOIN customers c USING (customer_id) WHERE i.tenant_id=?$w ORDER BY i.invoice_date DESC, i.invoice_id DESC LIMIT $limit",
      ps.result()*)(invoiceRow)

  private def invoiceExists(t: String, id: String) = rows("SELECT 1 FROM invoices WHERE tenant_id=? AND invoice_id=?", t, id)(_.getInt(1)).nonEmpty
  private def printableInvoice(t: String) =
    rows("SELECT i.invoice_id FROM invoices i WHERE i.tenant_id=? AND EXISTS (SELECT 1 FROM invoice_lines l WHERE l.invoice_id = i.invoice_id) ORDER BY i.invoice_date DESC LIMIT 1", t)(_.getString(1)).headOption

  private val formatNames = Map("camt" -> "ISO 20022 camt", "pacs.008" -> "ISO 20022 pacs.008", "mt940" -> "SWIFT MT940/942", "mt103" -> "SWIFT MT103",
    "bai2" -> "BAI2", "edi820" -> "EDI 820", "csv" -> "Bank CSV/TSV", "json" -> "JSON notification", "upi" -> "UPI notifications")

  def bankFiles(t: String): List[BankFile] =
    val dir = inbox(t).toFile
    // the format detection recorded when the file arrived (by content), else a guess from the name
    val read = rows("SELECT DISTINCT ON (file_name) file_name, format, profile FROM intake_messages WHERE tenant_id=? AND file_name IS NOT NULL AND format IS NOT NULL ORDER BY file_name, id DESC", t)(r =>
      r.getString(1) -> (formatNames.getOrElse(r.getString(2), r.getString(2)) + opt(r, 3).map(p => s" ($p)").getOrElse(""))).toMap
    Option(dir.listFiles()).getOrElse(Array.empty[java.io.File]).filter(_.isFile).sortBy(_.getName).toList.map { f =>
      BankFile(f.getName, f.length, java.time.Instant.ofEpochMilli(f.lastModified).toString.take(16).replace('T', ' '), read.getOrElse(f.getName, Formats.guess(f.getName)))
    }

  def upload(t: String, req: UploadRequest): BankFile =
    tenant(t)
    if !Rules.validFileName(req.name) then throw HttpError(400, "bad_file_name", "use letters, digits, dot, dash and underscore only")
    val bytes = req.content.getBytes(UTF_8)
    if bytes.length > Rules.maxUploadBytes then throw HttpError(413, "too_large", s"bank files over ${Rules.maxUploadBytes / 1024 / 1024} MB are not accepted here")
    if Files.exists(inbox(t).resolve(req.name)) then throw HttpError(409, "exists", s"${req.name} is already in the inbox")
    // detected by content and parsed now, so an unreadable file is refused at once instead of failing at the next run
    val r = IntakeApi.receive(t, "upload", bytes, Some(req.name), inInbox = false, req.by.filter(_.trim.nonEmpty).map(_.trim).getOrElse("console"))
    r.status match
      case "rejected" => throw HttpError(422, "unreadable", s"${req.name}: ${r.error.getOrElse("not a format we read")}")
      case "duplicate" => throw HttpError(409, "duplicate", s"${req.name} has the same content as a file already received (${r.detected})")
      case _ => bankFiles(t).find(_.name == req.name).get

  def bills(t: String): List[BillRow] =
    rows("""SELECT b.bill_id, b.vendor_id, v.name, b.vendor_bill_no, b.due_date::text, b.currency, b.gross_cents, b.open_cents, b.status, v.bank_verified
            FROM bills b JOIN vendors v USING (vendor_id) WHERE b.tenant_id=? ORDER BY b.due_date, b.bill_id""", t)(r =>
      BillRow(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.getString(6), r.getLong(7), r.getLong(8), r.getString(9), r.getBoolean(10)))

  def runs(t: String): List[RunRow] =
    val pays = rows("""SELECT p.run_id, p.payment_id, p.vendor_id, v.name, p.rail, p.currency, p.amount_cents,
                              (SELECT coalesce(sum(tds_cents),0) FROM payment_lines l WHERE l.payment_id = p.payment_id), p.status, p.bank_ref, p.reason_text
                       FROM payments p JOIN vendors v USING (vendor_id) WHERE p.tenant_id=? ORDER BY p.payment_id""", t)(r =>
      r.getString(1) -> PaymentRow(r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.getString(6), r.getLong(7), r.getLong(8),
        r.getString(9), opt(r, 10), opt(r, 11))).groupMap(_._1)(_._2)
    rows("""SELECT r.run_id, r.status, r.currency_mix, r.total_cents, to_char(r.created_at, 'YYYY-MM-DD HH24:MI'), r.file_name,
                   (SELECT string_agg(approver, ', ') FROM approvals a WHERE a.subject = r.run_id)
            FROM payment_runs r WHERE r.tenant_id=? ORDER BY r.created_at DESC, r.run_id""", t)(r =>
      RunRow(r.getString(1), r.getString(2), r.getString(3), r.getLong(4), r.getString(5), opt(r, 6), opt(r, 7), pays.getOrElse(r.getString(1), Nil)))

  // ---------- templates ----------
  private def checkDocType(d: String): Unit =
    if !Rules.docTypes.contains(d) then throw HttpError(404, "unknown_doc_type", s"$d (${Rules.docTypes.mkString(", ")})")

  def template(t: String, docType: String): TemplateInfo =
    checkDocType(docType)
    val versions = rows("SELECT version, active, created_by, to_char(created_at, 'YYYY-MM-DD HH24:MI') FROM document_templates WHERE tenant_id=? AND doc_type=? ORDER BY version DESC", t, docType)(r =>
      TemplateVersion(r.getInt(1), r.getBoolean(2), r.getString(3), r.getString(4)))
    rows("SELECT version, body FROM document_templates WHERE tenant_id=? AND doc_type=? AND active", t, docType)(r => (r.getInt(1), r.getString(2))).headOption match
      case Some((v, body)) => TemplateInfo(docType, Some(v), body, isDefault = false, versions)
      case None =>
        val body = Mcp("template-admin", "ui", t).call("documents", "get_default_template", ujson.Obj("doc_type" -> docType))("template").str
        TemplateInfo(docType, None, body, isDefault = true, versions)

  /** Check a draft, then render it with one of this tenant's real documents (or report why it does not work). */
  def preview(t: String, docType: String, body: String): Preview =
    checkDocType(docType)
    Invoicing.check(t, docType, body) match
      case Left(e) => Preview(valid = false, None, Some(e))
      case Right(_) =>
        val html =
          if docType == "payment_advice" then
            rows("SELECT payment_id FROM payments WHERE tenant_id=? ORDER BY payment_id LIMIT 1", t)(_.getString(1)).headOption.map(Payables.adviceHtml(t, _, Some(body)))
          else
            printableInvoice(t).map(id => Invoicing.renderHtml(t, id, Some(body)))
        Preview(valid = true, html.orElse(Some("<p>The template is valid. This tenant has no document of this type to preview it with yet.</p>")), None)

  def saveTemplate(t: String, docType: String, req: TemplateSave): Preview =
    checkDocType(docType)
    if !Rules.validApprover(req.author) then throw HttpError(400, "author_required", "say who is publishing this template")
    Invoicing.saveTemplate(t, docType, req.body, req.author.trim) match
      case Left(e) => Preview(valid = false, None, Some(e))
      case Right(v) => Preview(valid = true, None, Some(s"version $v is active"))

  // ---------- agent actions ----------
  def approveCase(t: String, caseId: String, req: ApproveRequest): ActionResult =
    if !Rules.validApprover(req.approver) then throw HttpError(400, "approver_required", "an approval needs the approver's name")
    caseDetail(t, caseId) // 404 for another tenant's case
    action(t)(CashApp.approve(caseId, req.approver.trim))

  def approveRun(t: String, runId: String, req: ApproveRequest): ActionResult =
    if !Rules.validApprover(req.approver) then throw HttpError(400, "approver_required", "an approval needs the approver's name")
    if !runs(t).exists(_.runId == runId) then throw HttpError(404, "unknown_run", s"no run $runId for $t")
    action(t)(Payables.approve(runId, req.approver.trim))

  /** Stand in for the bank (demo only): answer every released file with a pain.002, then apply them. */
  def simulateBank(t: String): ActionResult = action(t) {
    val dir = Path.of(Config.dataDir, "bank-responses", t)
    val before = Option(dir.toFile.listFiles()).map(_.map(_.getName).toSet).getOrElse(Set.empty)
    BankSim.respond(t)
    Option(dir.toFile.listFiles()).getOrElse(Array.empty[java.io.File]).filter(f => !before.contains(f.getName)).sortBy(_.getName)
      .foreach(f => Payables.status(t, f.getPath))
  }

  // ---------- routing ----------
  def route(method: String, path: List[String], body: => String, q: Map[String, String] = Map.empty, adminToken: Option[String] = None,
            raw: => Array[Byte] = Array.emptyByteArray, header: String => Option[String] = _ => None, remote: Option[String] = None): (Int, String) =
    def ok[T: ReadWriter](v: T) = (200, write(v))
    lazy val plan = Billing.current
    lazy val user = Access.directory.authenticate(header("Authorization"))
    path match
      case List("api","billing",event @ ("settled"|"refunded")) if method=="POST" =>
        ok(Billing.record(header("X-Billing-Token"),event,body))
      case List("api", "health") => (200, """{"ok":true}""")
      // single sign-on (OIDC) and directory provisioning (SCIM); both answer 404 when not configured
      case List("api", "sso") if method == "GET" => (200, ujson.Obj("enabled" -> Sso.configured.isDefined).render())
      case List("api", "sso", "start") if method == "GET" =>
        val s = Sso.configured.getOrElse(throw HttpError(404, "sso_off", "single sign-on is not configured"))
        (200, ujson.Obj("redirect" -> Sso.start(s)).render())
      case List("api", "sso", "callback") if method == "GET" =>
        val s = Sso.configured.getOrElse(throw HttpError(404, "sso_off", "single sign-on is not configured"))
        q.get("error").foreach(e => throw HttpError(401, "sso_refused", s"the identity provider said: $e"))
        LoginLimiter.check(remote.getOrElse("?"))
        Sso.callback(s, q.getOrElse("code", throw HttpError(400, "sso_code", "no code")), q.getOrElse("state", "")) match
          case i2c.agents.Users.Ok(token, u) => (200, ujson.Obj("token" -> s"s.$token", "name" -> u.name, "role" -> u.role).render())
          case i2c.agents.Users.Refused(why) => throw HttpError(401, "sso_refused", s"sign-in refused ($why)")
      case "api" :: "scim" :: "v2" :: rest =>
        Scim.authorize(header("Authorization"))
        Scim.route(method, rest, body, q, sys.env.getOrElse("SCIM_BASE_URL", "/api/scim/v2"))
      // password sign-in: a session token the web proxy keeps server-side (the browser only gets an opaque cookie)
      case List("api", "login") if method == "POST" =>
        val l = read[Login](body)
        LoginLimiter.check(remote.getOrElse("?"))
        i2c.agents.Users.login(l.username, l.password) match
          case i2c.agents.Users.Ok(token, u) =>
            (200, ujson.Obj("token" -> s"s.$token", "name" -> u.name, "role" -> u.role).render())
          case i2c.agents.Users.Refused(reason) =>
            LoginLimiter.failed(remote.getOrElse("?"))
            throw HttpError(401, if reason == "locked" then "locked" else "unauthorized",
              if reason == "locked" then "Too many attempts: the account is locked for 15 minutes" else "Check your name and password")
      case List("api", "logout") if method == "POST" =>
        user.sessionToken.foreach(i2c.agents.Users.logout); (200, """{"ok":true}""")
      case List("api", "reply") if method == "GET" => plan.require("ar"); ok(Collections.window(header("Authorization")))
      case List("api", "reply") if method == "POST" => plan.require("ar"); ok(Collections.reply(header("Authorization"),read[PaymentReply](body)))
      case List("api", "quote") if method == "GET" => ok(Market.invitation(header("Authorization")))
      case List("api", "quote") if method == "POST" => ok(Market.submit(header("Authorization"), read[QuoteTerms](body)))
      // webhooks from UPI providers and banks: signed per channel, no console token
      case List("api", "intake", t, channel) if method == "POST" =>
        plan.require("ar")
        tenant(t)
        val (status, r) = IntakeApi.webhook(t, channel, raw, header, remote)
        (status, write(r))
      // payment processor webhooks (Razorpay, Stripe, Cashfree, PayU, Adyen, PayPal): signed per processor
      case List("api", "collect", t, processor) if method == "POST" =>
        plan.require("ar")
        tenant(t)
        val (status, r) = CollectApi.webhook(t, processor, raw, header, remote)
        (status, write(r))
      // the customer's pay page: the token in the link is the only key
      case List("api", "pay", t, token) if method == "GET" => plan.require("ar"); tenant(t); ok(CollectApi.pay(t, token))
      case List("api", "admin", "audit") => AdminApi.authorize(adminToken); ok(IntakeApi.audit(None, q))
      case "api" :: "admin" :: rest => AdminApi.authorize(adminToken); AdminApi.route(method, rest, body, q)
      case List("api", "tenants") if method == "GET" => ok(tenants().filter(t => user.includes(t.id)))
      case List("api", "me") if method == "GET" =>
        val obj = ujson.Obj("name" -> user.name, "role" -> user.role, "auth" -> user.authMethod,
          "modules" -> ujson.Arr.from(plan.modules.toList.sorted.map(ujson.Str(_))), "checkout" -> Billing.checkout,
          "permissions" -> ujson.Arr.from(user.permissions.toList.sorted.map(ujson.Str(_))),
          "canCreate" -> (user.companies("*") && Set("individual","manager")(user.role)),
          "demo" -> sys.env.get("I2C_DEMO").contains("true"))
        user.email.foreach(e => obj("email") = e)
        (200, obj.render())
      case List("api", "tenants") if method == "POST" => user.createCompany(); plan.check(List("onboarding")); ok(Onboard.createTenant(read[NewTenant](body)))
      case "api" :: "t" :: t :: rest =>
        user.requireCompany(t)
        user.check(method, rest)
        plan.check(rest)
        tenant(t)
        TargetApi.route(user, t, method, rest, body, q).getOrElse((method, rest) match
          case ("POST", List("collections","review")) => ok(Collections.review(t,user.name,read[ReviewReminder](body)))
          case ("GET", List("voice")) => ok(Voice.status(t,user.voiceKey(header("Authorization").get)))
          case ("POST", List("voice","enroll")) => ok(Voice.enroll(t,user.name,user.voiceKey(header("Authorization").get),read[VoiceSample](body)))
          case ("POST", List("voice","delete")) => ok(Voice.remove(t,user.name,user.voiceKey(header("Authorization").get)))
          case ("POST", List("voice","preview")) => ok(Voice.preview(t,user.name,user.voiceKey(header("Authorization").get),read[VoicePreview](body)))
          case ("GET", List("collections")) => ok(Collections.board(t,q))
          case ("GET", List("collections","trail")) => ok(Collections.trail(t,q.getOrElse("invoice","")))
          case ("POST", List("collections","contact")) => ok(Collections.contact(t,user.name,read[APContact](body)))
          case ("POST", List("collections","prepare")) => ok(Collections.prepare(t,user.name,read[ReminderRequest](body)))
          case ("POST", List("collections",op @ ("email" | "confirm" | "revoke"))) =>
            ok(Collections.action(t,user.name,op,read[ReminderAction](body)))
          case ("GET", List("market", "assets")) => ok(Market.assets(t, q.getOrElse("kind","ar"), q.getOrElse("q","")))
          case ("GET", List("market", "services")) => ok(Market.services(t))
          case ("POST", List("market", "services")) => ok(Market.addService(t, user.name, read[ServiceProfile](body)))
          case ("POST", List("market", "services", id, op)) => ok(Market.updateService(t, user.name, id, op))
          case ("GET", List("market")) => ok(Market.listings(t).filter(l=>plan.modules(if l.kind=="ar" then "ar" else "ap")))
          case ("POST", List("market")) => ok(Market.publish(t, user.name, read[PublishListing](body)))
          case ("POST", List("market", id, "invite")) => ok(Market.invite(t, user.name, id, read[InviteFunder](body)))
          case ("POST", List("market", id, "withdraw")) => ok(Market.withdraw(t, user.name, id))
          case ("POST", List("market", id, "select", offer)) => ok(Market.select(t, user.name, id, offer))
          case ("GET", List("summary")) => ok(plan.summary(summary(t)))
          case ("GET", List("cases")) => ok(cases(t))
          case ("GET", List("cases", id)) => ok(caseDetail(t, id))
          case ("POST", List("cases", id, "approve")) =>
            // approval ceilings: a cash analyst approves up to the limit in the tenant policy
            i2c.agents.Roles.ceilingKey(user.role, i2c.agents.Roles.cashApprove).foreach { k =>
              val limit = i2c.agents.Policy.ceiling(i2c.agents.Policy.get(t), k)
              val d = caseDetail(t, id)
              if d.row.amountCents > limit then throw HttpError(403, "above_ceiling", s"${i2c.agents.Explain.money(d.row.amountCents, d.row.currency)} is above your approval limit")
            }
            ok(approveCase(t, id, ApproveRequest(user.name)))
          case ("POST", List("cases", id, "confirm")) =>
            val r = ApproveRequest(user.name)
            if !Rules.validApprover(r.approver) then throw HttpError(400, "name_required", "say who is confirming this match")
            caseDetail(t, id)
            ok(action(t)(CashApp.confirm(id, r.approver.trim)))
          // payment detection
          case ("GET", List("intake")) => ok(IntakeApi.overview(t))
          case ("PUT", List("intake", "settings")) => ok(IntakeApi.changeSettings(t, read[AutoModeChange](body).copy(by = user.name)))
          case ("POST", List("intake", "channels", id, "secret")) =>
            ok(IntakeApi.rotateSecret(t, id, user.name))
          case ("GET", List("audit")) => ok(IntakeApi.audit(Some(t), q))
          case ("POST", List("cash", "run")) => ok(action(t)(CashApp.run(t)))
          case ("POST", List("cash", "resume")) => ok(action(t)(CashApp.resume(t)))
          case ("GET" | "POST", List(kind @ ("invoices" | "bills" | "receipts" | "payments"), "originals")) =>
            (200, Originals.handle(user, t, kind, q, method, body).render())
          case ("GET", List("invoices")) => ok(invoices(t, q))
          case ("GET", List("invoices", id, "html")) =>
            if !invoiceExists(t, id) then throw HttpError(404, "unknown_invoice", s"no invoice $id for $t")
            ok(Html(Invoicing.renderHtml(t, id)))
          case ("GET", List("bank-files")) => ok(bankFiles(t))
          case ("POST", List("bank-files")) => ok(upload(t, read[UploadRequest](body)))
          case ("GET", List("bills")) => ok(bills(t))
          case ("GET", List("runs")) => ok(runs(t))
          case ("POST", List("runs", "propose")) =>
            val r = read[ProposeRequest](body); ok(action(t)(Payables.propose(t, r.asOf, r.executionDate)))
          case ("POST", List("runs", id, "approve")) => ok(approveRun(t, id, ApproveRequest(user.name)))
          case ("POST", List("runs", "release")) => ok(action(t)(Payables.release(t, read[ReleaseRequest](body).executionDate)))
          case ("POST", List("runs", "simulate-bank")) => ok(simulateBank(t))
          case ("POST", List("runs", "match-debits")) => ok(action(t)(Payables.debits(t)))
          case ("GET", List("payments", id, "advice")) =>
            if !runs(t).exists(_.payments.exists(_.paymentId == id)) then throw HttpError(404, "unknown_payment", s"no payment $id for $t")
            ok(Html(Payables.adviceHtml(t, id)))
          case ("GET", List("templates", d)) => ok(template(t, d))
          case ("POST", List("templates", d, "preview")) => ok(preview(t, d, read[TemplateDraft](body).body))
          case ("PUT", List("templates", d)) => ok(saveTemplate(t, d, read[TemplateSave](body).copy(author = user.name)))
          // payment requests, settlement, routes (who acted is always the signed-in person)
          case ("GET", List("requests")) => ok(CollectApi.overview(t))
          case ("POST", List("requests")) => ok(CollectApi.create(t, read[NewPaymentRequest](body).copy(by = user.name)))
          case ("GET", List("requests", id)) => ok(CollectApi.detail(t, id))
          case ("POST", List("requests", id, "clear")) =>
            val a = read[RequestAction](body).copy(by = user.name); i2c.agents.PaymentRequests.clear(t, id, a); ok(CollectApi.detail(t, id))
          case ("POST", List("requests", id, "cancel")) =>
            val a = read[RequestAction](body).copy(by = user.name); i2c.agents.PaymentRequests.cancel(t, id, a); ok(CollectApi.detail(t, id))
          case ("POST", List("requests", id, "simulate")) =>
            ok(CollectApi.simulate(t, id, read[SimulateProcessor](body), sys.env.getOrElse("I2C_SELF_URL", s"http://localhost:${sys.env.getOrElse("PORT", "8090")}")))
          case ("POST", List("settle")) => ok(CollectApi.settle(t, read[ManualSettlement](body).copy(by = user.name)))
          case ("POST", List("routes")) =>
            val request=read[RouteQuery](body)
            plan.require(if request.direction=="collect" then "ar" else "ap")
            ok(CollectApi.routes(t,request))
          case ("POST", List("routes", "clear")) =>
            val a = read[RouteClearance](body).copy(by = user.name)
            i2c.agents.PaymentRequests.clearRoute(t, a.subject, a.by, a.note, a.days)
            ok(ActionResult(true, List(s"${a.subject} cleared by ${a.by.trim} for ${a.days} days"), None))
          // needs attention, customers, credit
          case ("GET", List("attention")) => ok(plan.attention(Insights.attention(t)))
          case ("GET", List("customers")) => ok(Insights.customers(t, q))
          case ("GET", List("customers", id)) => ok(Insights.customer(t, id))
          case ("POST", List("check-order")) => ok(Insights.checkOrder(t, read[CheckOrderRequest](body)))
          case ("GET", List("orders")) => ok(Insights.orders(t, q))
          case ("POST", List("orders", id, "override")) => ok(Insights.overrideOrder(t, id, read[OrderOverride](body).copy(person = user.name)))
          case ("POST", List("risk", "score")) => ok(action(t)(i2c.agents.Risk.score(t, java.time.LocalDate.now())))
          case ("POST", List("risk", "orders")) => ok(action(t)(i2c.agents.Risk.decideOrders(t, java.time.LocalDate.now())))
          // onboarding
          case ("GET", List("onboarding")) => ok(plan.onboarding(Onboard.status(t)))
          case ("POST", List("bank-accounts")) => ok(plan.onboarding(Onboard.addBankAccount(t, read[NewBankAccount](body))))
          case ("GET", List("known", kind)) => ok(Onboard.known(t, kind))
          case ("POST", List("import")) =>
            val req=read[ImportRequest](body)
            plan.require(if Set("vendors","bills")(req.kind) then "ap" else "ar")
            ok(Onboard.importCsv(t, req))
          case _ => throw HttpError(404, "not_found", s"$method /${path.mkString("/")}"))
      case _ => throw HttpError(404, "not_found", s"$method /${path.mkString("/")}")

  final class Servlet extends HttpServlet:
    override def service(req: HttpServletRequest, resp: HttpServletResponse): Unit =
      val path = Option(req.getRequestURI).getOrElse("/").split('/').toList.filter(_.nonEmpty).map(java.net.URLDecoder.decode(_, UTF_8))
      lazy val raw =
        if path.lastOption.contains("originals") then
          val bytes = req.getInputStream.readNBytes(7100001)
          if bytes.length > 7100000 then throw HttpError(413,"too_large","Maximum original size is 5 MiB.")
          bytes
        else req.getInputStream.readAllBytes()
      lazy val body = String(raw, UTF_8)
      val (status, json) =
        val q = Option(req.getQueryString).toList.flatMap(_.split('&')).flatMap { kv =>
          kv.split("=", 2) match
            case Array(k, v) => Some(java.net.URLDecoder.decode(k, UTF_8) -> java.net.URLDecoder.decode(v, UTF_8))
            case Array(k) if k.nonEmpty => Some(java.net.URLDecoder.decode(k, UTF_8) -> "")
            case _ => None
        }.toMap
        val remote = Option(req.getHeader("X-Forwarded-For")).map(_.split(',').head.trim).orElse(Option(req.getRemoteAddr))
        // a tenant's routes run with row-level security held to that tenant
        def go() = route(req.getMethod, path, body, q, Option(req.getHeader("X-Admin-Token")), raw, h => Option(req.getHeader(h)), remote)
        try (path match
          case "api" :: "t" :: t :: _ => i2c.agents.Db.withTenant(t)(go())
          case _ => go())
        catch
          case e: HttpError => (e.status, write(ApiError(e.code, e.message)))
          case e: ToolError => (409, write(ApiError(e.code, e.message)))
          case e: upickle.core.AbortException => (400, write(ApiError("bad_request", e.getMessage)))
          case e: ujson.ParseException => (400, write(ApiError("bad_json", e.getMessage)))
          case e: java.sql.SQLException if Option(e.getSQLState).exists(_.startsWith("23")) => (409, write(ApiError("conflict", e.getMessage.linesIterator.next())))
          case e: Exception =>
            e.printStackTrace()
            (500, write(ApiError("internal_error", String.valueOf(e.getMessage))))
      resp.setStatus(status)
      resp.setContentType(if path.take(2) == List("api", "scim") then "application/scim+json; charset=utf-8" else "application/json; charset=utf-8")
      resp.setHeader("Cache-Control", "no-store")
      resp.setHeader("X-Content-Type-Options", "nosniff")
      resp.setHeader("X-Frame-Options", "DENY")
      resp.setHeader("Referrer-Policy", "no-referrer")
      resp.setHeader("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'")
      if status != 204 then resp.getOutputStream.write(json.getBytes(UTF_8))

  def main(args: Array[String]): Unit =
    val _ = Access.directory
    val port = sys.env.getOrElse("PORT", "8090").toInt
    val server = Server(port)
    val ctx = ServletContextHandler()
    ctx.setContextPath("/")
    ctx.addServlet(ServletHolder(Servlet()), "/*")
    server.setHandler(ctx)
    i2c.agents.Platform.migrate()
    server.start()
    IntakeApi.start()
    i2c.agents.PaymentRequests.migrate()
    Background.start()
    println(s"I2C API on :$port (data ${Config.dataDir}, gateway ${Config.gatewayUrl})")
    server.join()
