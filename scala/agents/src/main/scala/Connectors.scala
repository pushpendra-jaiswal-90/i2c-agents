package i2c.agents

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.time.{Duration, LocalDate}
import java.util.{Base64, UUID}
import scala.jdk.CollectionConverters.*
import scala.util.Try

/** Connectors to the outside world, each with a sandbox mode that works with no account and a live mode that needs the
  * customer's credentials (kept in the secrets store, never in config):
  *
  *  - bank_sftp      pull statements from the bank's SFTP into the inbox (detection reads them), push payment files
  *                   from the outbox; the bank's host key is pinned (SHA-256 fingerprint) in live mode
  *  - bank_api       pull credits from a bank's REST API (OAuth2 client credentials), saved as JSON the bank-api
  *                   event profile reads
  *  - sap_journal    post the day's balanced journal to SAP S/4HANA (Journal Entry Bulk Create, SOAP); sandbox writes
  *                   the request and a simulated confirmation
  *  - whatsapp       WhatsApp Cloud API template messages; email: Resend. Both suppressed under a legal hold
  *  - credit_bureau  the bureau's report file (CSV: customer or tax id, score, rating, defaults) into bureau_reports
  *  - tally, mcs     the company's books (TallyPrime, MCSCA): read and reconciled with AR and AP, see Books
  *
  * A connector that keeps failing is switched off after 3 failures and says why; every run is audited. */
object Connectors:
  final case class Connector(tenant: String, id: String, kind: String, mode: String, config: ujson.Obj, enabled: Boolean,
                             lastRun: Option[String], lastResult: Option[String], failures: Int):
    def json = ujson.Obj("id" -> id, "kind" -> kind, "mode" -> mode, "config" -> config, "enabled" -> enabled,
      "lastRun" -> lastRun.map(ujson.Str(_)).getOrElse(ujson.Null), "lastResult" -> lastResult.map(ujson.Str(_)).getOrElse(ujson.Null), "failures" -> failures)
    def str(k: String): Option[String] = config.value.get(k).flatMap(_.strOpt).filter(_.nonEmpty)
    def need(k: String): String = str(k).getOrElse(throw ToolError("connector_config", s"$id needs config $k"))
    def secret(name: String): String = Secrets.get(tenant, need(name), s"connector:$id")
      .getOrElse(throw ToolError("connector_secret", s"$id: secret ${need(name)} is not in the secrets store"))

  val kinds = Set("bank_sftp", "bank_api", "sap_journal", "whatsapp", "email", "credit_bureau") ++ Books.kinds
  private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
  private def dir(parts: String*): Path = { val p = Path.of(Config.dataDir, parts*); Files.createDirectories(p); p }

  // ---------- registry ----------
  private def row(r: java.sql.ResultSet) = Connector(r.getString(1), r.getString(2), r.getString(3), r.getString(4), ujson.read(r.getString(5)).obj.pipe(ujson.Obj.from),
    r.getBoolean(6), Option(r.getString(7)), Option(r.getString(8)), r.getInt(9))
  extension [A](a: A) private def pipe[B](f: A => B): B = f(a)
  private val cols = "tenant_id, connector_id, kind, mode, config::text, enabled, to_char(last_run_at,'YYYY-MM-DD HH24:MI'), last_result, failures"

  def list(tenant: String): List[Connector] =
    Platform.migrate(); Db.use(db => Db.rows(db, s"SELECT $cols FROM connectors WHERE tenant_id=? ORDER BY connector_id", tenant)(row))
  def get(tenant: String, id: String): Connector =
    Db.use(db => Db.rows(db, s"SELECT $cols FROM connectors WHERE tenant_id=? AND connector_id=?", tenant, id)(row)).headOption
      .getOrElse(throw ToolError("unknown_connector", id))

  /** The checks a connector's settings must pass before they are saved. Config may name secrets (keys ending in
    * _secret) but never hold one: a value that looks like a credential is refused. */
  def validate(id: String, kind: String, mode: String, config: ujson.Obj): Unit =
    if !id.matches("[a-z0-9][a-z0-9-]{1,39}") then throw ToolError("bad_id", "connector ids are 2-40 characters: a-z, 0-9, -")
    if !kinds(kind) then throw ToolError("bad_kind", s"kind is one of ${kinds.toList.sorted.mkString(", ")}")
    if !Set("sandbox", "live")(mode) then throw ToolError("bad_mode", "mode is sandbox or live")
    for (k, v) <- config.value do
      if Set("password", "token", "api_key", "client_secret", "private_key", "secret", "access_token").contains(k) || k.endsWith("_password") then
        throw ToolError("secret_in_config", s"$k looks like a credential: store it with the secrets store and name it as ${k}_secret")
    if kind == "mcs" && mode == "live" && Seq("host", "database", "user", "company", "year").exists(k => !config.value.get(k).flatMap(_.strOpt).exists(_.nonEmpty)) then
      throw ToolError("connector_config", "live MCSCA needs host, database, user, company and year (and password_secret for the read-only account)")
    if kind == "tally" && mode == "live" then
      val u = config.value.get("url").flatMap(_.strOpt).getOrElse("http://localhost:9000")
      if !scala.util.Try(java.net.URI.create(u)).toOption.exists(x => Set("http", "https")(x.getScheme) && x.getHost != null) then
        throw ToolError("connector_config", "live Tally needs url: TallyPrime's XML server, for example http://tally-pc:9000")
      // without it, Tally reads and books into whichever company is open on that PC
      if !config.value.get("company").flatMap(_.strOpt).exists(_.trim.nonEmpty) then
        throw ToolError("connector_config", "live Tally needs company: the company name exactly as Tally shows it")
    if Books.kinds(kind) then config.value.get("export_from").flatMap(_.strOpt).filter(_.trim.nonEmpty).foreach { d =>
      if Try(LocalDate.parse(d.trim)).isFailure then throw ToolError("connector_config", s"export_from '$d' is not a date (yyyy-mm-dd)")
    }
    if kind == "bank_sftp" && mode == "live" && !config.value.contains("host_key_sha256") then
      throw ToolError("host_key_required", "live SFTP needs the bank's host key fingerprint (host_key_sha256)")

  def put(tenant: String, id: String, kind: String, mode: String, config: ujson.Obj, by: String): Connector =
    Platform.migrate()
    validate(id, kind, mode, config)
    val before = Try(get(tenant, id)).toOption
    Db.use(db => Db.exec(db,
      """INSERT INTO connectors(tenant_id, connector_id, kind, mode, config, created_by) VALUES (?,?,?,?,?::jsonb,?)
         ON CONFLICT (tenant_id, connector_id) DO UPDATE SET kind=EXCLUDED.kind, mode=EXCLUDED.mode, config=EXCLUDED.config, enabled=true, failures=0""",
      tenant, id, kind, mode, config.render(), by))
    Audit.log(tenant, by, if before.isEmpty then "connector.created" else "connector.changed", id, ujson.Obj("kind" -> kind, "mode" -> mode),
      before.map(b => ujson.Obj("mode" -> b.mode, "config" -> b.config)), Some(ujson.Obj("mode" -> mode, "config" -> config)))
    get(tenant, id)

  def setEnabled(tenant: String, id: String, on: Boolean, by: String): Unit =
    Db.use(db => Db.exec(db, "UPDATE connectors SET enabled=?, failures=0 WHERE tenant_id=? AND connector_id=?", on, tenant, id))
    Audit.log(tenant, by, if on then "connector.enabled" else "connector.disabled", id)

  /** Run one connector now (or on its schedule). Returns a one-line result. */
  def run(tenant: String, id: String, by: String): String =
    val c = get(tenant, id)
    if !c.enabled then throw ToolError("connector_off", s"$id is switched off${c.lastResult.map(r => s" ($r)").getOrElse("")}")
    val result = Try(c.kind match
      case "bank_sftp" => Sftp.sync(c)
      case "bank_api" => BankApi.pull(c)
      case "sap_journal" => Sap.post(c, LocalDate.now(), by)
      case "credit_bureau" => Bureau.load(c)
      case "tally" | "mcs" => Books.sync(c, by)
      case other => s"$other sends messages when collections asks; nothing to pull")
    val (text, failed) = result.fold(e => (s"failed: ${e.getMessage}", true), r => (r, false))
    Db.use(db => Db.exec(db,
      """UPDATE connectors SET last_run_at=now(), last_result=?, failures = CASE WHEN ? THEN failures + 1 ELSE 0 END,
           enabled = CASE WHEN ? AND failures + 1 >= 3 THEN false ELSE enabled END WHERE tenant_id=? AND connector_id=?""", text.take(500), failed, failed, tenant, id))
    Audit.log(tenant, by, if failed then "connector.failed" else "connector.ran", id, ujson.Obj("result" -> text.take(300)))
    if failed then throw ToolError("connector_failed", text)
    text

  private def record(c: Connector, direction: String, name: String, bytes: Array[Byte]): Boolean =
    Db.use(db => Db.exec(db, "INSERT INTO connector_files(tenant_id, connector_id, direction, name, sha256, bytes) VALUES (?,?,?,?,?,?) ON CONFLICT DO NOTHING",
      c.tenant, c.id, direction, name, Platform.sha256(new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1)), bytes.length)) == 1

  // ---------- bank SFTP ----------
  object Sftp:
    import org.apache.sshd.client.SshClient
    import org.apache.sshd.sftp.client.{SftpClient, SftpClientFactory}
    import org.apache.sshd.common.config.keys.KeyUtils

    /** In sandbox the "bank" is a folder: DATA_DIR/sandbox/sftp/<tenant>/<connector>/{outgoing,incoming}. */
    def sync(c: Connector): String =
      val remoteIn = c.str("remote_statements_dir").getOrElse("outgoing")
      val remoteOut = c.str("remote_upload_dir").getOrElse("incoming")
      val pattern = c.str("pattern").getOrElse(".*").r
      val inbox = dir("inbox", c.tenant)
      // Statement collection must not release payment files for an AR-only subscription.
      val uploads = if Subscriptions.active()("ap") then
        scala.util.Using.resource(Files.list(dir("outbox", c.tenant, "bank")))(_.iterator().asScala.filter(f=>Files.isRegularFile(f)).toList)
      else Nil
      if c.mode == "sandbox" then
        val root = dir("sandbox", "sftp", c.tenant, c.id)
        val from = dir("sandbox", "sftp", c.tenant, c.id, remoteIn); val to = dir("sandbox", "sftp", c.tenant, c.id, remoteOut)
        var got = 0; var sent = 0
        for f <- Files.list(from).iterator().asScala.toList if Files.isRegularFile(f) && pattern.matches(f.getFileName.toString) do
          val b = Files.readAllBytes(f)
          if record(c, "in", f.getFileName.toString, b) then { Files.write(inbox.resolve(f.getFileName), b); got += 1 }
        for f <- uploads do
          val b = Files.readAllBytes(f)
          if record(c, "out", f.getFileName.toString, b) then { Files.write(to.resolve(f.getFileName), b); sent += 1 }
        s"sandbox: $got statement file(s) in, $sent payment file(s) out ($root)"
      else
        val client = SshClient.setUpDefaultClient()
        val pinned = c.need("host_key_sha256").stripPrefix("SHA256:")
        client.setServerKeyVerifier((_, _, key) => KeyUtils.getFingerPrint(org.apache.sshd.common.digest.BuiltinDigests.sha256, key).stripPrefix("SHA256:") == pinned)
        client.start()
        try
          val session = client.connect(c.need("user"), c.need("host"), c.str("port").flatMap(_.toIntOption).getOrElse(22)).verify(15000).getSession
          try
            c.str("password_secret").foreach(_ => session.addPasswordIdentity(c.secret("password_secret")))
            c.str("private_key_secret").foreach { _ =>
              val pem = c.secret("private_key_secret")
              org.apache.sshd.common.util.security.SecurityUtils.loadKeyPairIdentities(null, null, java.io.ByteArrayInputStream(pem.getBytes(UTF_8)), null)
                .asScala.foreach(session.addPublicKeyIdentity)
            }
            session.auth().verify(15000)
            val sftp = SftpClientFactory.instance().createSftpClient(session)
            try
              var got = 0; var sent = 0
              for e <- sftp.readDir(remoteIn).asScala.toList if e.getAttributes.isRegularFile && pattern.matches(e.getFilename) do
                val b = Using(sftp.read(s"$remoteIn/${e.getFilename}"))(_.readAllBytes())
                if record(c, "in", e.getFilename, b) then { Files.write(inbox.resolve(e.getFilename), b); got += 1 }
              for f <- uploads do
                val b = Files.readAllBytes(f)
                if record(c, "out", f.getFileName.toString, b) then
                  // write under a temporary name, then rename, so the bank never picks up half a file
                  val tmp = s"$remoteOut/.${f.getFileName}.part"
                  Using(sftp.write(tmp))(_.write(b))
                  sftp.rename(tmp, s"$remoteOut/${f.getFileName}")
                  sent += 1
              s"live: $got statement file(s) in, $sent payment file(s) out (${c.need("host")})"
            finally sftp.close()
          finally session.close()
        finally client.stop()
    private def Using[A <: AutoCloseable, B](a: A)(f: A => B): B = try f(a) finally a.close()

  // ---------- bank REST API ----------
  object BankApi:
    /** OAuth2 client credentials, then GET <base>/<transactions_path>?fromDate=..; credits saved as one JSON file. */
    def pull(c: Connector): String =
      val since = c.str("since_days").flatMap(_.toIntOption).getOrElse(2)
      val from = LocalDate.now().minusDays(since)
      val body =
        if c.mode == "sandbox" then sandboxCredits(c.tenant)
        else
          val token = c.str("token_url").map { url =>
            val form = s"grant_type=client_credentials&client_id=${enc(c.need("client_id"))}&client_secret=${enc(c.secret("client_secret_secret"))}" +
              c.str("scope").map(s => s"&scope=${enc(s)}").getOrElse("")
            val r = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(15)).header("Content-Type", "application/x-www-form-urlencoded")
              .POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofString())
            if r.statusCode() != 200 then throw ToolError("bank_auth", s"token endpoint answered ${r.statusCode()}")
            ujson.read(r.body())("access_token").str
          }
          val url = s"${c.need("base_url").stripSuffix("/")}/${c.str("transactions_path").getOrElse("transactions").stripPrefix("/")}?${c.str("from_param").getOrElse("fromDate")}=$from"
          val req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30)).header("Accept", "application/json")
          token.foreach(t => req.header("Authorization", s"Bearer $t"))
          c.str("api_key_secret").foreach(_ => req.header(c.str("api_key_header").getOrElse("X-API-Key"), c.secret("api_key_secret")))
          val r = http.send(req.GET().build(), HttpResponse.BodyHandlers.ofString())
          if r.statusCode() != 200 then throw ToolError("bank_api", s"transactions endpoint answered ${r.statusCode()}")
          val j = ujson.read(r.body())
          c.str("items_field").map(f => j(f)).getOrElse(j).render()
      val items = ujson.read(body).arr
      if items.isEmpty then "no new credits"
      else
        val bytes = body.getBytes(UTF_8)
        val name = s"${c.id}-${LocalDate.now()}-${Platform.sha256(body).take(8)}.bank-api.json"
        if record(c, "in", name, bytes) then { Files.write(dir("inbox", c.tenant).resolve(name), bytes); s"${items.size} credit(s) saved as $name" }
        else "nothing new"
    private def enc(s: String) = java.net.URLEncoder.encode(s, UTF_8)

    /** Sandbox: one credit for an open invoice, in the shape of config/event-profiles/bank-api.json. */
    def sandboxCredits(tenant: String): String =
      val inv = Db.use(db => Db.rows(db, "SELECT i.invoice_id, i.open_cents, i.currency, c.name FROM invoices i JOIN customers c USING (customer_id) WHERE i.tenant_id=? AND i.open_cents>0 ORDER BY i.due_date LIMIT 1", tenant)(r =>
        (r.getString(1), r.getLong(2), r.getString(3), r.getString(4)))).headOption
      ujson.Arr.from(inv.toList.map((id, amt, ccy, name) => ujson.Obj("creditDebitFlag" -> "C", "utr" -> s"SANDBOX${LocalDate.now().toString.replace("-", "")}${id.filter(_.isDigit).takeRight(6)}",
        "amount" -> (BigDecimal(amt) / 100).toString, "currency" -> ccy, "remitterName" -> name.toUpperCase, "narration" -> s"NEFT $id",
        "creditDate" -> LocalDate.now().toString, "mode" -> "NEFT"))).render()

  // ---------- SAP S/4HANA journal ----------
  object Sap:
    /** Journal Entry Bulk Create request (SOAP, JournalEntryBulkCreateRequest) for the day's balanced journal. Field names
      * follow SAP's published service; check the company code, document type and accounts with the customer's SAP team. */
    def requestXml(tenant: String, day: LocalDate, csv: String, companyCode: String, docType: String, user: String): String =
      val rows = csv.linesIterator.drop(1).filter(_.nonEmpty).map(_.split(";", -1)).toList
      val docs = rows.groupBy(_(6)).toList.sortBy(_._1)
      def esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
      val now = java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC).withNano(0)
      val entries = docs.map { (doc, ls) =>
        val ccy = ls.head(4)
        val items = ls.map { l =>
          val (key, acct, amt) = (l(7), l(8), BigDecimal(l(9)))
          val signed = if Set("40", "09").contains(key) then amt else -amt
          val party = if key == "15" || key == "19" then s"<DebitCreditCode>H</DebitCreditCode><Debtor>${esc(acct)}</Debtor>" else s"<GLAccount>${esc(acct)}</GLAccount><DebitCreditCode>S</DebitCreditCode>"
          s"""      <${if key == "15" || key == "19" then "DebtorItem" else "Item"}><ReferenceDocumentItem>${ls.indexOf(l) + 1}</ReferenceDocumentItem>$party<AmountInTransactionCurrency currencyCode="$ccy">${signed.bigDecimal.toPlainString}</AmountInTransactionCurrency><AssignmentReference>${esc(l(10))}</AssignmentReference><DocumentItemText>${esc(l(11))}</DocumentItemText></${if key == "15" || key == "19" then "DebtorItem" else "Item"}>"""
        }.mkString("\n")
        s"""  <JournalEntryCreateRequest>
           |    <MessageHeader><ID>${esc(s"$tenant-$day-$doc")}</ID><CreationDateTime>$now</CreationDateTime></MessageHeader>
           |    <JournalEntry>
           |      <OriginalReferenceDocumentType>BKPFF</OriginalReferenceDocumentType>
           |      <OriginalReferenceDocument>${esc(doc)}</OriginalReferenceDocument>
           |      <OriginalReferenceDocumentLogicalSystem>I2C</OriginalReferenceDocumentLogicalSystem>
           |      <BusinessTransactionType>RFBU</BusinessTransactionType>
           |      <AccountingDocumentType>${esc(docType)}</AccountingDocumentType>
           |      <DocumentReferenceID>${esc(ls.head(5))}</DocumentReferenceID>
           |      <CreatedByUser>${esc(user)}</CreatedByUser>
           |      <CompanyCode>${esc(companyCode)}</CompanyCode>
           |      <DocumentDate>$day</DocumentDate>
           |      <PostingDate>$day</PostingDate>
           |$items
           |    </JournalEntry>
           |  </JournalEntryCreateRequest>""".stripMargin
      }.mkString("\n")
      s"""<?xml version="1.0" encoding="UTF-8"?>
         |<soapenv:Envelope xmlns:soapenv="http://schemas.xmlsoap.org/soap/envelope/" xmlns:sfin="http://sap.com/xi/SAPSCORE/SFIN">
         |<soapenv:Header/>
         |<soapenv:Body>
         |<sfin:JournalEntryBulkCreateRequest>
         |  <MessageHeader><ID>${esc(s"$tenant-$day")}</ID><CreationDateTime>$now</CreationDateTime></MessageHeader>
         |$entries
         |</sfin:JournalEntryBulkCreateRequest>
         |</soapenv:Body>
         |</soapenv:Envelope>
         |""".stripMargin

    def post(c: Connector, day: LocalDate, by: String): String =
      val j = Integrations.journal(c.tenant, day, dryRun = true, by)
      if !j("balanced").bool then throw ToolError("unbalanced", s"the journal for $day does not balance: ${j("problems").arr.map(_.str).mkString("; ")}")
      if j("documents").num == 0 then return s"no postings on $day"
      val xml = requestXml(c.tenant, day, j("csv").str, c.str("company_code").getOrElse(c.tenant.take(4).toUpperCase), c.str("document_type").getOrElse("DZ"), c.str("user").getOrElse("I2C"))
      val bytes = xml.getBytes(UTF_8)
      val name = s"SAP-JE-${c.tenant}-$day.xml"
      if !record(c, "out", name, bytes) then return s"$name was already sent"
      val out = dir("outbox", c.tenant, "erp")
      Files.write(out.resolve(name), bytes)
      if c.mode == "sandbox" then
        Files.writeString(out.resolve(s"SAP-JE-${c.tenant}-$day.confirmation.xml"),
          s"""<JournalEntryBulkCreateConfirmation><Log><MaximumLogItemSeverityCode>1</MaximumLogItemSeverityCode><Item><Note>sandbox: ${j("documents").num.toInt} document(s) accepted</Note></Item></Log></JournalEntryBulkCreateConfirmation>""")
        s"sandbox: ${j("documents").num.toInt} document(s), request and simulated confirmation in outbox/${c.tenant}/erp"
      else
        val req = HttpRequest.newBuilder(URI.create(c.need("url"))).timeout(Duration.ofSeconds(60)).header("Content-Type", "text/xml; charset=utf-8")
        c.str("password_secret").foreach(_ => req.header("Authorization", "Basic " + Base64.getEncoder.encodeToString(s"${c.need("username")}:${c.secret("password_secret")}".getBytes(UTF_8))))
        val r = http.send(req.POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build(), HttpResponse.BodyHandlers.ofString())
        if r.statusCode() / 100 != 2 then throw ToolError("sap_refused", s"SAP answered ${r.statusCode()}")
        Outbox.emit(c.tenant, "erp.journal_posted", name, ujson.Obj("day" -> day.toString, "documents" -> j("documents")))
        s"live: ${j("documents").num.toInt} document(s) sent to SAP (HTTP ${r.statusCode()})"

  // ---------- customer messages ----------
  object Messaging:
    /** Send one collections message. Legal hold suppresses it; sandbox writes it to outbox/<tenant>/messages. */
    def send(tenant: String, channel: String, customer: Option[String], recipient: String, text: String, template: Option[String], by: String): ujson.Obj =
      Platform.migrate()
      if !Set("whatsapp", "email")(channel) then throw ToolError("bad_channel", "whatsapp or email")
      val id = s"MSG-${UUID.randomUUID().toString.take(10)}"
      val c = list(tenant).find(x => x.kind == channel && x.enabled)
      val mode = c.map(_.mode).getOrElse("sandbox")
      def store(status: String, provider: Option[String], detail: String) =
        Db.use(db => Db.exec(db, "INSERT INTO outbound_messages(message_id, tenant_id, channel, customer_id, recipient, body_sha256, mode, status, provider_id, detail) VALUES (?,?,?,?,?,?,?,?,?,?)",
          id, tenant, channel, customer.orNull, recipient, Platform.sha256(text), mode, status, provider.orNull, detail.take(300)))
        Audit.log(tenant, by, s"message.$status", customer.getOrElse(recipient), ujson.Obj("message_id" -> id, "channel" -> channel))
        ujson.Obj("messageId" -> id, "status" -> status, "mode" -> mode, "detail" -> detail)
      if customer.exists(Memory.legalHold(tenant, _)) || Policy.get(tenant)("legal_hold").bool then
        return store("suppressed_legal_hold", None, "not sent: legal hold")
      if mode == "sandbox" then
        Files.writeString(dir("outbox", tenant, "messages").resolve(s"$id.json"), ujson.Obj("channel" -> channel, "to" -> recipient,
          "template" -> template.map(ujson.Str(_)).getOrElse(ujson.Null), "text" -> text).render(indent = 1))
        return store("sandbox", None, s"written to outbox/$tenant/messages/$id.json")
      val cn = c.get
      val (req, body) = channel match
        case "whatsapp" =>
          // Cloud API: a pre-approved template outside the 24-hour window, else a text message
          val to = recipient.filter(_.isDigit)
          val b = template match
            case Some(t) => ujson.Obj("messaging_product" -> "whatsapp", "to" -> to, "type" -> "template",
              "template" -> ujson.Obj("name" -> t, "language" -> ujson.Obj("code" -> cn.str("language").getOrElse("en")),
                "components" -> ujson.Arr(ujson.Obj("type" -> "body", "parameters" -> ujson.Arr(ujson.Obj("type" -> "text", "text" -> text.take(1000)))))))
            case None => ujson.Obj("messaging_product" -> "whatsapp", "to" -> to, "type" -> "text", "text" -> ujson.Obj("body" -> text.take(4096)))
          (HttpRequest.newBuilder(URI.create(s"${cn.str("base_url").getOrElse("https://graph.facebook.com/v23.0")}/${cn.need("phone_number_id")}/messages"))
            .header("Authorization", s"Bearer ${cn.secret("token_secret")}"), b)
        case _ =>
          (HttpRequest.newBuilder(URI.create(cn.str("base_url").getOrElse("https://api.resend.com") + "/emails")).header("Authorization", s"Bearer ${cn.secret("api_key_secret")}")
            .header("Idempotency-Key", id),
            ujson.Obj("from" -> cn.need("from"), "to" -> ujson.Arr(recipient), "subject" -> cn.str("subject").getOrElse("Payment reminder"), "text" -> text))
      val r = Try(http.send(req.timeout(Duration.ofSeconds(15)).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body.render())).build(),
        HttpResponse.BodyHandlers.ofString()))
      r match
        case scala.util.Success(res) if res.statusCode() / 100 == 2 =>
          val pid = Try(ujson.read(res.body())).toOption.flatMap(j => j.obj.get("id").flatMap(_.strOpt).orElse(j.obj.get("messages").flatMap(_.arr.headOption).flatMap(_.obj.get("id")).flatMap(_.strOpt)))
          store("sent", pid, s"HTTP ${res.statusCode()}")
        case scala.util.Success(res) => store("failed", None, s"provider answered ${res.statusCode()}")
        case scala.util.Failure(e) => store("failed", None, e.getMessage)

  // ---------- credit bureau ----------
  object Bureau:
    /** CSV with a header: customer_id or tax_id (GSTIN/PAN/DUNS), score, rating, defaults_12m, report_date. Rows that
      * match no customer are counted, not loaded. Sandbox generates a report for every customer from its risk score. */
    def load(c: Connector): String =
      val bureau = c.str("bureau").getOrElse("bureau")
      val folder = dir("inbox", c.tenant, "bureau")
      if c.mode == "sandbox" && !Files.list(folder).iterator().asScala.exists(_.toString.endsWith(".csv")) then
        val rows = Db.use(db => Db.rows(db, "SELECT c.customer_id, coalesce(r.credit_score, 0.1) FROM customers c LEFT JOIN risk_scores r USING (tenant_id, customer_id) WHERE c.tenant_id=?", c.tenant)(r =>
          (r.getString(1), r.getDouble(2))))
        Files.writeString(folder.resolve(s"sandbox-$bureau-${LocalDate.now()}.csv"), ("customer_id,score,rating,defaults_12m,report_date" :: rows.map((id, p) =>
          val score = (900 - p * 600).round.toInt.max(300).min(900)
          s"$id,$score,${if score >= 750 then "A" else if score >= 650 then "B" else if score >= 550 then "C" else "D"},${if p > 0.5 then 1 else 0},${LocalDate.now()}")).mkString("\n") + "\n")
      var loaded = 0; var unknown = 0; var files = 0
      for f <- Files.list(folder).iterator().asScala.toList.sortBy(_.toString) if f.toString.endsWith(".csv") do
        val bytes = Files.readAllBytes(f)
        if record(c, "in", f.getFileName.toString, bytes) then
          files += 1
          val lines = new String(bytes, UTF_8).linesIterator.filter(_.trim.nonEmpty).toList
          val head = lines.head.toLowerCase.split(',').map(_.trim).toList
          def col(r: Array[String], n: String) = head.indexOf(n) match { case -1 => None; case i => r.lift(i).map(_.trim).filter(_.nonEmpty) }
          for line <- lines.tail do
            val r = line.split(",", -1)
            val cust = col(r, "customer_id").orElse(col(r, "tax_id").flatMap(t => Db.use(db => Db.rows(db,
              "SELECT customer_id FROM customers WHERE tenant_id=? AND (upper(coalesce(gstin,''))=upper(?) OR substr(upper(coalesce(gstin,'')),3,10)=upper(?))", c.tenant, t, t)(_.getString(1))).headOption))
              .filter(id => Db.use(db => Db.rows(db, "SELECT 1 FROM customers WHERE tenant_id=? AND customer_id=?", c.tenant, id)(_.getInt(1))).nonEmpty)
            (cust, col(r, "score").flatMap(_.toIntOption)) match
              case (Some(id), Some(score)) =>
                Db.use(db => Db.exec(db,
                  """INSERT INTO bureau_reports(tenant_id, customer_id, bureau, report_date, score, rating, defaults_12m, file_name) VALUES (?,?,?,?,?,?,?,?)
                     ON CONFLICT (tenant_id, customer_id, bureau, report_date) DO UPDATE SET score=EXCLUDED.score, rating=EXCLUDED.rating, defaults_12m=EXCLUDED.defaults_12m""",
                  c.tenant, id, bureau, col(r, "report_date").flatMap(d => Try(LocalDate.parse(d)).toOption).getOrElse(LocalDate.now()), score,
                  col(r, "rating").orNull, col(r, "defaults_12m").flatMap(_.toIntOption).getOrElse(0), f.getFileName.toString))
                loaded += 1
              case _ => unknown += 1
      s"$files file(s): $loaded report(s) loaded, $unknown row(s) matched no customer"

    /** The latest report for a customer, for credit decisions. */
    def latest(tenant: String, customer: String): Option[(String, Int, Option[String], Int, String)] =
      Db.use(db => Db.rows(db, "SELECT bureau, score, rating, defaults_12m, report_date::text FROM bureau_reports WHERE tenant_id=? AND customer_id=? ORDER BY report_date DESC LIMIT 1",
        tenant, customer)(r => (r.getString(1), r.getInt(2), Option(r.getString(3)), r.getInt(4), r.getString(5)))).headOption

  /** Scheduled pulls (Background): every enabled pull connector whose interval has passed. */
  def due(): List[Connector] =
    Platform.migrate()
    Db.use(db => Db.rows(db, s"""SELECT $cols FROM connectors WHERE enabled AND kind IN ('bank_sftp','bank_api','credit_bureau','tally','mcs')
      AND (last_run_at IS NULL OR last_run_at < now() - make_interval(mins => coalesce((config->>'every_minutes')::int, 15)))""")(row))
