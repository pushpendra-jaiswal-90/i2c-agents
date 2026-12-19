package i2c.agents

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.time.Duration
import java.util.UUID

/** Outbound integration: the outbox relay to webhook subscribers, and the ERP journal export.
  *
  * Webhooks: every domain event is offered to each active subscription whose types match. A delivery is POSTed with
  * `X-I2C-Event`, `X-I2C-Delivery`, `X-I2C-Timestamp` and `X-I2C-Signature: sha256=HMAC(secret, ts + "." + body)`.
  * A failure is retried with backoff (1, 4, 16, 64 minutes); after five attempts the delivery is dead-lettered and can
  * be replayed by an admin.
  *
  * Journal: posted cash applications become a balanced SAP FI journal (document header + line items, posting keys
  * 40/50) per day, as CSV for a BAPI_ACC_DOCUMENT_POST or LSMW load. A dry run checks the balance and writes nothing. */
object Integrations:
  // ---------- webhooks ----------
  final case class Subscription(id: String, url: String, types: List[String], active: Boolean, createdBy: String, createdAt: String)

  def subscriptions(tenant: String): List[Subscription] =
    Platform.migrate()
    Db.use(db => Db.rows(db, "SELECT id, url, event_types, active, created_by, to_char(created_at,'YYYY-MM-DD HH24:MI') FROM webhook_subscriptions WHERE tenant_id=? ORDER BY created_at", tenant)(r =>
      Subscription(r.getString(1), r.getString(2), r.getArray(3).getArray.asInstanceOf[Array[String]].toList, r.getBoolean(4), r.getString(5), r.getString(6))))

  /** Returns the subscription and its signing secret, shown once. */
  def subscribe(tenant: String, url: String, types: List[String], by: String): (Subscription, String) =
    Platform.migrate()
    val u = scala.util.Try(URI.create(url.trim)).getOrElse(throw ToolError("invalid_url", "not a URL"))
    val local = Set("localhost", "127.0.0.1", "::1").contains(Option(u.getHost).getOrElse(""))
    if !(u.getScheme == "https" || (u.getScheme == "http" && (local || sys.env.get("I2C_DEMO").contains("true")))) then
      throw ToolError("invalid_url", "webhooks go to https URLs (http only to localhost or in the demo)")
    if types.isEmpty then throw ToolError("invalid_types", "name at least one event type, or *")
    val id = s"WH-${UUID.randomUUID().toString.take(8)}"
    val secret = Platform.randomToken(24)
    Db.use(db => Db.exec(db, "INSERT INTO webhook_subscriptions(id, tenant_id, url, event_types, secret, created_by) VALUES (?,?,?,?::text[],?,?)",
      id, tenant, url.trim, "{" + types.map(_.trim).mkString(",") + "}", secret, by))
    // offer events from now on, not history
    Audit.log(tenant, by, "webhook.subscribed", id, ujson.Obj("url" -> url.trim, "types" -> ujson.Arr.from(types.map(ujson.Str(_)))))
    (subscriptions(tenant).find(_.id == id).get, secret)

  def setActive(tenant: String, id: String, active: Boolean, by: String): Unit =
    Db.use(db => Db.exec(db, "UPDATE webhook_subscriptions SET active=? WHERE tenant_id=? AND id=?", active, tenant, id))
    Audit.log(tenant, by, if active then "webhook.enabled" else "webhook.disabled", id)

  /** Fan new events out to matching subscriptions (once per event and subscription). */
  def enqueue(): Int =
    Platform.migrate()
    Db.use(db => Db.exec(db,
      """INSERT INTO event_deliveries(event_id, subscription_id)
         SELECT e.id, s.id FROM domain_events e JOIN webhook_subscriptions s ON s.tenant_id = e.tenant_id AND s.active
           AND ('*' = ANY(s.event_types) OR e.type = ANY(s.event_types)) AND e.created_at >= s.created_at
         ON CONFLICT DO NOTHING"""))

  private lazy val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build()
  private val backoffMinutes = List(1, 4, 16, 64)
  val maxAttempts = 5

  /** Deliver what is due. Safe to run from several processes: each delivery is claimed with SKIP LOCKED. */
  def deliver(limit: Int = 50): (Int, Int) =
    enqueue()
    var ok = 0; var failed = 0
    val due = Db.use { db =>
      db.setAutoCommit(false)
      val rows = Db.rows(db,
        """SELECT d.event_id, d.subscription_id, d.attempts, s.url, s.secret, e.type, e.tenant_id, e.subject, e.payload::text, to_char(e.created_at AT TIME ZONE 'UTC','YYYY-MM-DD"T"HH24:MI:SS"Z"')
           FROM event_deliveries d JOIN webhook_subscriptions s ON s.id = d.subscription_id JOIN domain_events e ON e.id = d.event_id
           WHERE d.status='pending' AND d.next_at <= now() ORDER BY d.next_at LIMIT ? FOR UPDATE OF d SKIP LOCKED""", limit)(r =>
        (r.getLong(1), r.getString(2), r.getInt(3), r.getString(4), r.getString(5), r.getString(6), r.getString(7), Option(r.getString(8)), r.getString(9), r.getString(10)))
      // push the claimed rows out a minute so a parallel relay does not pick them up while we send
      rows.foreach(x => Db.exec(db, "UPDATE event_deliveries SET next_at = now() + interval '1 minute' WHERE event_id=? AND subscription_id=?", x._1, x._2))
      db.commit(); rows
    }
    for (eventId, subId, attempts, url, secret, kind, tenant, subject, payload, at) <- due do
      val body = ujson.Obj("id" -> eventId, "type" -> kind, "tenant" -> tenant, "subject" -> subject.map(ujson.Str(_)).getOrElse(ujson.Null),
        "created_at" -> at, "data" -> ujson.read(payload)).render()
      val ts = (System.currentTimeMillis() / 1000).toString
      val (status, error) =
        try
          val req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
            .header("X-I2C-Event", kind).header("X-I2C-Delivery", s"$eventId-$subId").header("X-I2C-Timestamp", ts)
            .header("X-I2C-Signature", "sha256=" + Platform.hmacHex(secret, s"$ts.$body"))
            .POST(HttpRequest.BodyPublishers.ofString(body)).build()
          val res = http.send(req, HttpResponse.BodyHandlers.discarding())
          (Some(res.statusCode()), if res.statusCode() / 100 == 2 then None else Some(s"HTTP ${res.statusCode()}"))
        catch case e: Exception => (None, Some(e.getClass.getSimpleName + ": " + String.valueOf(e.getMessage).take(200)))
      val n = attempts + 1
      Db.use(db => error match
        case None =>
          ok += 1
          Db.exec(db, "UPDATE event_deliveries SET status='delivered', attempts=?, last_status=?, last_error=NULL, delivered_at=now() WHERE event_id=? AND subscription_id=?",
            n, status.orNull, eventId, subId)
        case Some(err) =>
          failed += 1
          val dead = n >= maxAttempts
          Db.exec(db, s"UPDATE event_deliveries SET status=?, attempts=?, last_status=?, last_error=?, next_at = now() + (? * interval '1 minute') WHERE event_id=? AND subscription_id=?",
            if dead then "dead" else "pending", n, status.orNull, err, backoffMinutes.lift(n - 1).getOrElse(64), eventId, subId)
          if dead then Audit.log(tenant, "system:webhooks", "webhook.dead_lettered", subId, ujson.Obj("event_id" -> eventId, "error" -> err)))
    (ok, failed)

  def deliveries(tenant: String, status: Option[String]): List[ujson.Obj] =
    Platform.migrate()
    Db.use(db => Db.rows(db,
      """SELECT d.event_id, d.subscription_id, e.type, d.status, d.attempts, d.last_status, coalesce(d.last_error,''), to_char(e.created_at,'YYYY-MM-DD HH24:MI'), to_char(d.next_at,'YYYY-MM-DD HH24:MI')
         FROM event_deliveries d JOIN domain_events e ON e.id = d.event_id WHERE e.tenant_id=? AND (?::text IS NULL OR d.status=?) ORDER BY e.id DESC LIMIT 200""",
      tenant, status, status)(r => ujson.Obj("eventId" -> r.getLong(1), "subscriptionId" -> r.getString(2), "type" -> r.getString(3), "status" -> r.getString(4),
      "attempts" -> r.getInt(5), "lastStatus" -> Option(r.getObject(6)).map(_ => ujson.Num(r.getInt(6))).getOrElse(ujson.Null), "lastError" -> r.getString(7),
      "createdAt" -> r.getString(8), "nextAt" -> r.getString(9))))

  def replay(tenant: String, eventId: Long, subId: String, by: String): Unit =
    val n = Db.use(db => Db.exec(db,
      "UPDATE event_deliveries d SET status='pending', attempts=0, next_at=now() FROM domain_events e WHERE e.id=d.event_id AND e.tenant_id=? AND d.event_id=? AND d.subscription_id=? AND d.status='dead'",
      tenant, eventId, subId))
    if n == 0 then throw ToolError("not_found", "no dead-lettered delivery with that id")
    Audit.log(tenant, by, "webhook.replayed", subId, ujson.Obj("event_id" -> eventId))

  def events(tenant: String, limit: Int = 100): List[ujson.Obj] =
    Platform.migrate()
    Db.use(db => Db.rows(db, "SELECT id, type, coalesce(subject,''), payload::text, to_char(created_at,'YYYY-MM-DD HH24:MI') FROM domain_events WHERE tenant_id=? ORDER BY id DESC LIMIT ?",
      tenant, limit)(r => ujson.Obj("id" -> r.getLong(1), "type" -> r.getString(2), "subject" -> r.getString(3), "payload" -> ujson.read(r.getString(4)), "at" -> r.getString(5))))

  // ---------- SAP FI journal ----------
  final case class JournalLine(docNo: Int, postingKey: String, account: String, amount: Long, assignment: String, text: String)

  /** GL accounts used by the journal; a tenant overrides them in its policy under erp_accounts. */
  val defaultAccounts = Map("bank_clearing" -> "113100", "receivable" -> "140000", "deductions" -> "880000", "tds" -> "154100", "bank_charges" -> "479000", "on_account" -> "140090")

  def journal(tenant: String, day: java.time.LocalDate, dryRun: Boolean, by: String): ujson.Obj =
    Platform.migrate()
    val accounts = defaultAccounts ++ Policy.get(tenant).obj.get("erp_accounts").map(_.obj.map((k, v) => k -> v.str).toMap).getOrElse(Map.empty)
    val (company, ccyDefault) = Db.use(db => Db.rows(db, "SELECT tenant_id, base_currency FROM tenants WHERE tenant_id=?", tenant)(r => (r.getString(1), r.getString(2)))).head
    case class Posting(id: String, ref: String, ccy: String, total: Long, apps: List[(String, String, Long, Long, Option[String])], tds: Long, charges: Long, onAccount: Long)
    val postings = Db.use { db =>
      Db.rows(db, "SELECT posting_id, payment_ref, currency, total_cents FROM postings WHERE tenant_id=? AND created_at::date = ? ORDER BY created_at, posting_id", tenant, day)(r =>
        (r.getString(1), r.getString(2), r.getString(3), r.getLong(4))).map { (id, ref, ccy, total) =>
        val apps = Db.rows(db, "SELECT a.invoice_id, i.customer_id, a.applied_cents, a.deduction_cents, a.reason_code FROM applications a JOIN invoices i USING (invoice_id) WHERE a.posting_id=?", id)(r =>
          (r.getString(1), r.getString(2), r.getLong(3), r.getLong(4), Option(r.getString(5))))
        val tds = Db.rows(db, "SELECT coalesce(sum(amount_cents),0) FROM tds_receivable WHERE tenant_id=? AND payment_ref=?", tenant, ref)(_.getLong(1)).head
        val chg = Db.rows(db, "SELECT coalesce(sum(amount_cents),0) FROM bank_charges WHERE tenant_id=? AND payment_ref=?", tenant, ref)(_.getLong(1)).head
        val held = Db.rows(db, "SELECT coalesce(sum(amount_cents),0) FROM on_account WHERE tenant_id=? AND payment_ref=? AND kind='held'", tenant, ref)(_.getLong(1)).head
        Posting(id, ref, ccy, total, apps, tds, chg, held)
      }
    }
    val lines = List.newBuilder[(String, JournalLine)]
    var unbalanced = List.empty[String]
    postings.zipWithIndex.foreach { (p, i) =>
      val doc = i + 1
      val ls = List.newBuilder[JournalLine]
      // debit bank clearing with the cash received (applied + on account), credit receivables with what each invoice closed
      ls += JournalLine(doc, "40", accounts("bank_clearing"), p.total + p.onAccount, p.ref, s"Receipt ${p.ref}")
      for (inv, cust, applied, ded, reason) <- p.apps do
        ls += JournalLine(doc, "15", cust, -(applied + ded), inv, s"Clear $inv")
      val tdsPart = p.tds
      val dedPart = p.apps.map(_._4).sum - tdsPart
      if tdsPart > 0 then ls += JournalLine(doc, "40", accounts("tds"), tdsPart, p.ref, "TDS receivable")
      if dedPart > 0 then ls += JournalLine(doc, "40", accounts("deductions"), dedPart, p.ref, "Customer deductions")
      if p.charges > 0 then
        ls += JournalLine(doc, "40", accounts("bank_charges"), p.charges, p.ref, "Bank charges")
        ls += JournalLine(doc, "15", p.apps.headOption.map(_._2).getOrElse(accounts("receivable")), -p.charges, p.ref, "Charges absorbed")
      if p.onAccount > 0 then ls += JournalLine(doc, "19", p.apps.headOption.map(_._2).getOrElse(accounts("on_account")), -p.onAccount, p.ref, "Payment on account")
      val sum = ls.result().map(_.amount).sum
      if sum != 0 then unbalanced = s"${p.ref} off by $sum" :: unbalanced
      ls.result().foreach(l => lines += p.ccy -> l)
    }
    val all = lines.result()
    val header = "BUKRS;BLDAT;BUDAT;BLART;WAERS;XBLNR;BELNR;BSCHL;HKONT_OR_KUNNR;WRBTR;ZUONR;SGTXT"
    val csv = (header :: all.map { (ccy, l) =>
      val amt = BigDecimal(math.abs(l.amount)) / 100
      List(company.take(4).toUpperCase, day, day, "DZ", ccy, l.assignment.take(16), f"${l.docNo}%010d", l.postingKey, l.account, amt.bigDecimal.toPlainString,
        l.assignment.take(18), l.text.take(50)).mkString(";")
    }).mkString("\n") + "\n"
    val balanced = unbalanced.isEmpty
    val file = if dryRun || !balanced || postings.isEmpty then None else
      val dir = Path.of(Config.dataDir, "outbox", tenant, "erp")
      Files.createDirectories(dir)
      val f = dir.resolve(s"FI-JOURNAL-$tenant-$day.csv")
      Files.writeString(f, csv, UTF_8)
      Outbox.emit(tenant, "erp.journal_exported", f.getFileName.toString, ujson.Obj("day" -> day.toString, "documents" -> postings.size), Some(s"journal:$tenant:$day:${Platform.sha256(csv).take(12)}"))
      Some(f.getFileName.toString)
    Audit.log(tenant, by, if dryRun then "erp.journal_dry_run" else "erp.journal_exported", s"journal:$day",
      ujson.Obj("documents" -> postings.size, "lines" -> all.size, "balanced" -> balanced, "file" -> file.map(ujson.Str(_)).getOrElse(ujson.Null)))
    ujson.Obj("day" -> day.toString, "dryRun" -> dryRun, "documents" -> postings.size, "lines" -> all.size, "balanced" -> balanced,
      "problems" -> ujson.Arr.from(unbalanced.map(ujson.Str(_))), "file" -> file.map(ujson.Str(_)).getOrElse(ujson.Null), "preview" -> csv.linesIterator.take(40).mkString("\n"), "csv" -> csv,
      "currency" -> postings.headOption.map(_.ccy).getOrElse(ccyDefault))
