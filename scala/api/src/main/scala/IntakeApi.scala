package i2c.server

import i2c.agents.{Audit, CashApp, Config, Db, Hashing, Intake, Mcp, Schema, Settings, ToolError}
import i2c.api.*
import java.nio.charset.{CharacterCodingException, CodingErrorAction}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.sql.ResultSet
import java.util.concurrent.{ConcurrentHashMap, Executors, ScheduledExecutorService, TimeUnit}
import scala.util.control.NonFatal

/** Payment detection: every way a payment can reach us goes through `receive`.
  *   webhooks   POST /api/intake/<tenant>/<channel>  (UPI providers, bank APIs, SWIFT pacs.008/camt.054), signed per channel
  *   uploads    the console's Bank files page and `i2c bank upload`
  *   inbox      files that land in data/inbox/<tenant>/ (host-to-host SFTP, a SWIFT service bureau, a copy), polled every few seconds
  * `receive` records the message, detects the format from the content, parses it through the gateway (agent
  * payment-intake, read-only), stores it in the inbox and queues a detection run: cash application for payments seen
  * for the first time, under the tenant's auto mode. Every step is written to the audit trail. */
object IntakeApi:
  private val maxBytes = 5 * 1024 * 1024
  private val watchEverySeconds = sys.env.get("INTAKE_WATCH_SECONDS").flatMap(_.toIntOption).getOrElse(5)
  private val scheduler: ScheduledExecutorService = Executors.newScheduledThreadPool(2, r => { val t = Thread(r, "intake"); t.setDaemon(true); t })
  private val pending = ConcurrentHashMap.newKeySet[String]()

  private def rows[T](sql: String, params: Any*)(f: ResultSet => T): List[T] = Db.use(c => Db.rows(c, sql, params*)(f))
  private def opt(r: ResultSet, i: Int) = Option(r.getString(i))
  private def inbox(t: String) = Path.of(Config.dataDir, "inbox", t)

  def start(): Unit =
    Schema.migrate()
    Intake.ensureDemoChannels()
    scheduler.scheduleWithFixedDelay(() => try watch() catch case NonFatal(e) => System.err.println(s"intake watcher: $e"),
      watchEverySeconds.toLong, watchEverySeconds.toLong, TimeUnit.SECONDS)
    println(s"payment detection: webhooks at /api/intake/<tenant>/<channel>, inbox watched every ${watchEverySeconds}s")

  // ---------- receive ----------
  private def text(bytes: Array[Byte]): Option[String] =
    try Some(UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString)
    catch case _: CharacterCodingException => None

  private def ext(format: String) = format match
    case "camt" | "pacs.008" => "xml"
    case "json" | "upi" => "json"
    case "mt940" | "mt103" => "fin"
    case "bai2" => "bai"
    case "edi820" => "820"
    case _ => "txt"

  private def record(t: String, channel: String, sha: String, file: Option[String], bytes: Int, format: Option[String], profile: Option[String],
                     status: String, payments: Int, error: Option[String], remote: Option[String]): Long =
    rows("""INSERT INTO intake_messages(tenant_id, channel_id, sha256, file_name, bytes, format, profile, status, payments, error, remote_addr)
            VALUES (?,?,?,?,?,?,?,?,?,?,?) RETURNING id""", t, channel, sha, file, bytes, format, profile, status, payments, error, remote)(_.getLong(1)).head

  /** @param keepName for uploads: store under the name the person gave; None names the file after channel, time and hash.
    * @param inInbox  the file is already in the inbox (the watcher found it). */
  def receive(t: String, channel: String, bytes: Array[Byte], keepName: Option[String], inInbox: Boolean, actor: String,
              remote: Option[String] = None, profile: Option[String] = None): IntakeResult =
    Schema.migrate()
    val sha = Hashing.sha256(bytes)
    val prior = rows("SELECT id, status, format, profile, payments FROM intake_messages WHERE tenant_id=? AND sha256=? AND status IN ('accepted','no_payments') ORDER BY id LIMIT 1", t, sha)(r =>
      (r.getLong(1), r.getString(2), opt(r, 3), opt(r, 4), r.getInt(5))).headOption
    prior match
      case Some((id, _, fmt, prof, n)) =>
        // A provider retrying a webhook, or the same file uploaded twice: acknowledged, never processed again.
        val mid = record(t, channel, sha, keepName.filter(_ => inInbox), bytes.length, fmt, prof, "duplicate", 0, Some(s"same content as message $id"), remote)
        Audit.log(t, actor, "intake.duplicate", s"message $mid", ujson.Obj("channel" -> channel, "same_as" -> id, "sha256" -> sha))
        IntakeResult(mid, "duplicate", fmt, prof, s"already received as message $id", Nil, None)
      case None =>
        def reject(reason: String): IntakeResult =
          val mid = record(t, channel, sha, keepName.filter(_ => inInbox), bytes.length, None, profile, "rejected", 0, Some(reason), remote)
          Audit.log(t, actor, "intake.rejected", s"message $mid", ujson.Obj("channel" -> channel, "reason" -> reason, "bytes" -> bytes.length,
            "file" -> keepName.map(ujson.Str(_)).getOrElse(ujson.Null)))
          IntakeResult(mid, "rejected", None, profile, "", Nil, Some(reason))
        if bytes.length > maxBytes then return reject(s"larger than ${maxBytes / 1024 / 1024} MB")
        val content = text(bytes) match
          case Some(c) => c
          case None => return reject("not UTF-8 text")
        val parsed =
          try Right(Mcp("payment-intake", s"intake-${sha.take(8)}", t).call("bank-remittance", "parse_statement",
            ujson.Obj("format" -> "auto", "content" -> content, "profile" -> profile.map(ujson.Str(_)).getOrElse(ujson.Null))))
          catch case e: ToolError => Left(e.message.replaceAll("^[a-z_]+: ", ""))
        parsed match
          case Left(reason) => reject(reason)
          case Right(p) =>
            val format = p("format").str
            val prof = p.obj.get("profile").flatMap(_.strOpt)
            val credits = p("items").arr.filter(_("direction").str == "CRDT").toList
            // the profile goes in the name ("razorpay-va__...json") so every later read of the file uses the same field map
            val name = keepName.getOrElse(prof.map(_ + "__").getOrElse("") + f"$channel-${java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))}-${sha.take(8)}.${ext(format)}")
            if !inInbox then
              Files.createDirectories(inbox(t))
              val target = inbox(t).resolve(name)
              if Files.exists(target) then throw Api.HttpError(409, "exists", s"$name is already in the inbox")
              Files.write(target, bytes)
            val status = if credits.nonEmpty then "accepted" else "no_payments"
            val mid = record(t, channel, sha, Some(name), bytes.length, Some(format), prof, status, credits.size, None, remote)
            val items = credits.map(i => DetectedItem(i("bank_ref").str, i("currency").str, i("amount_cents").num.toLong, i("rail").str,
              i.obj.get("counterparty_name").flatMap(_.strOpt).orElse(i.obj.get("vpa").flatMap(_.strOpt))))
            Audit.log(t, actor, "intake.received", s"message $mid", ujson.Obj("channel" -> channel, "format" -> format,
              "profile" -> prof.map(ujson.Str(_)).getOrElse(ujson.Null), "detected" -> p("detected"), "file" -> name, "bytes" -> bytes.length,
              "sha256" -> sha, "skipped" -> p("skipped"),
              "payments" -> ujson.Arr.from(items.map(i => ujson.Obj("ref" -> i.paymentRef, "currency" -> i.currency, "amount_cents" -> i.amountCents, "rail" -> i.rail)))))
            if credits.nonEmpty then detect(t, channel)
            IntakeResult(mid, status, Some(format), prof, p("detected").str, items, None)

  // ---------- detection runs ----------
  /** Queue cash application for this tenant's newly detected payments. Arrivals within a second share one run, and
    * runs for a tenant never overlap with each other or with a person's action in the console. */
  def detect(t: String, channel: String): Unit =
    if pending.add(t) then
      scheduler.schedule((() => {
        pending.remove(t)
        Billing.current.require("ar")
        val r = Api.action(t)(CashApp.run(t, onlyNew = true, channel = channel))
        val summary = r.log.filter(l => l.startsWith("summary") || l.contains("already detected") || l.contains("auto mode"))
        if r.ok then Audit.log(t, "agent:cash-application", "detect.run", channel, ujson.Obj("summary" -> ujson.Arr.from(summary.map(ujson.Str(_)))))
        else Audit.log(t, "agent:cash-application", "detect.failed", channel, ujson.Obj("error" -> r.error.getOrElse(""), "output" -> ujson.Arr.from(r.log.takeRight(10).map(ujson.Str(_)))))
      }): Runnable, 1, TimeUnit.SECONDS)

  // ---------- inbox watcher ----------
  private def watch(): Unit =
    if !Billing.current.modules("ar") then return
    for t <- rows("SELECT tenant_id FROM tenants ORDER BY tenant_id")(_.getString(1)) do
      val s = rows("SELECT watch_inbox, baselined_at IS NOT NULL FROM tenant_settings WHERE tenant_id=?", t)(r => (r.getBoolean(1), r.getBoolean(2))).headOption
      s match
        case None | Some((_, false)) => Intake.baseline(t, "system:watcher") // first look: what is already there is not new
        case Some((false, _)) => ()
        case Some((true, _)) =>
          val files = Option(inbox(t).toFile.listFiles()).getOrElse(Array.empty[java.io.File])
            .filter(f => f.isFile && !f.getName.startsWith(".") && System.currentTimeMillis() - f.lastModified() > 2000) // still being written
          if files.nonEmpty then
            val known = rows("SELECT DISTINCT file_name FROM intake_messages WHERE tenant_id=? AND file_name IS NOT NULL", t)(_.getString(1)).toSet
            for f <- files.sortBy(_.getName) if !known.contains(f.getName) do
              try receive(t, "inbox", Files.readAllBytes(f.toPath), Some(f.getName), inInbox = true, "system:watcher")
              catch case NonFatal(e) => System.err.println(s"intake watcher $t/${f.getName}: $e")

  // ---------- webhooks ----------
  def webhook(t: String, channel: String, body: Array[Byte], header: String => Option[String], remote: Option[String]): (Int, IntakeResult) =
    val ch = rows("SELECT kind, profile, signature, secret, enabled FROM intake_channels WHERE tenant_id=? AND channel_id=?", t, channel)(r =>
      (r.getString(1), opt(r, 2), r.getString(3), r.getString(4), r.getBoolean(5))).headOption
    ch match
      case None => throw Api.HttpError(404, "unknown_channel", s"no channel $channel for $t")
      case Some((kind, _, _, _, _)) if kind == "upload" || kind == "h2h_sftp" =>
        throw Api.HttpError(404, "not_a_webhook", s"$channel is a $kind channel, not a webhook")
      case Some((kind, profile, _, _, _)) if kind == "processor" =>
        throw Api.HttpError(404, "processor_channel", s"$channel is a payment processor: it posts to /api/collect/$t/${profile.getOrElse("")}")
      case Some((_, _, _, _, false)) => throw Api.HttpError(403, "channel_disabled", s"$channel is disabled")
      case Some((_, profile, scheme, secret, true)) =>
        Intake.verify(scheme, secret, body, header, java.time.Instant.now().getEpochSecond) match
          case Some(reason) =>
            Audit.log(t, s"webhook:$channel", "intake.signature_failed", channel, ujson.Obj("reason" -> reason, "remote" -> remote.getOrElse(""), "bytes" -> body.length))
            throw Api.HttpError(401, "bad_signature", reason)
          case None =>
            val r = receive(t, channel, body, None, inInbox = false, s"webhook:$channel", remote, profile)
            (if r.status == "rejected" then 422 else if r.status == "duplicate" then 200 else 202, r)

  // ---------- console ----------
  def settings(t: String): AutoMode =
    val s = Settings.get(t)
    AutoMode(s.autoPost, s.minConfidence, s.watchInbox, s.updatedBy, s.updatedAt)

  def changeSettings(t: String, c: AutoModeChange): AutoMode =
    Detection.checkChange(c) match
      case Nil => Settings.set(t, c.autoPost, c.minConfidence, c.watchInbox, c.by.trim); settings(t)
      case errors => throw Api.HttpError(400, "invalid_settings", errors.mkString(" "))

  def channels(t: String): List[Channel] =
    rows("SELECT channel_id, kind, profile, signature, enabled, created_by, to_char(created_at, 'YYYY-MM-DD HH24:MI') FROM intake_channels WHERE tenant_id=? ORDER BY kind, channel_id", t)(r =>
      val kind = r.getString(2)
      Channel(r.getString(1), kind, opt(r, 3), r.getString(4), r.getBoolean(5),
        Option.when(kind != "upload" && kind != "h2h_sftp")(s"/api/intake/$t/${r.getString(1)}"), r.getString(6), r.getString(7)))

  def rotateSecret(t: String, channel: String, by: String): ChannelSecret =
    if by.trim.length < 2 then throw Api.HttpError(400, "name_required", "say who is rotating the secret")
    val scheme = rows("SELECT signature FROM intake_channels WHERE tenant_id=? AND channel_id=?", t, channel)(_.getString(1)).headOption
      .getOrElse(throw Api.HttpError(404, "unknown_channel", s"no channel $channel for $t"))
    val secret = Intake.newSecret()
    Db.use(db => Db.exec(db, "UPDATE intake_channels SET secret=? WHERE tenant_id=? AND channel_id=?", secret, t, channel))
    Audit.log(t, by.trim, "channel.secret_rotated", channel, ujson.Obj("signature" -> scheme)) // the secret itself is never logged
    val how = scheme match
      case "razorpay" => "Set this as the webhook secret in the Razorpay dashboard. Razorpay signs each body: X-Razorpay-Signature = hex(HMAC-SHA256(secret, body))."
      case "cashfree" => "Use this as the Cashfree webhook secret: x-webhook-signature = base64(HMAC-SHA256(secret, x-webhook-timestamp + body))."
      case _ => "Sign each request: X-I2C-Timestamp = unix seconds, X-I2C-Signature = sha256=hex(HMAC-SHA256(secret, timestamp + \".\" + body)). Requests more than 5 minutes old are refused."
    ChannelSecret(channel, scheme, secret, how)

  def messages(t: String, limit: Int = 50): List[IntakeMessage] =
    rows(s"""SELECT id, to_char(received_at, 'YYYY-MM-DD HH24:MI:SS'), channel_id, file_name, bytes, format, profile, status, payments, error
             FROM intake_messages WHERE tenant_id=? AND status <> 'baseline' ORDER BY id DESC LIMIT $limit""", t)(r =>
      IntakeMessage(r.getLong(1), r.getString(2), r.getString(3), opt(r, 4), r.getInt(5), opt(r, 6), opt(r, 7), r.getString(8), r.getInt(9), opt(r, 10)))

  def payments(t: String, limit: Int = 100): List[DetectedPayment] =
    rows(s"""SELECT d.payment_ref, d.currency, d.amount_cents, d.rail, d.payer, d.first_channel, d.first_format, to_char(d.detected_at, 'YYYY-MM-DD HH24:MI:SS'),
                    d.sources::text, d.confirmed_by_statement, c.case_id, c.status, c.exception_type, c.confidence, c.customer_id
             FROM detected_payments d LEFT JOIN cases c ON c.tenant_id = d.tenant_id AND c.payment_ref = d.payment_ref
             WHERE d.tenant_id=? ORDER BY d.detected_at DESC, d.payment_ref LIMIT $limit""", t)(r =>
      val sources = ujson.read(r.getString(9)).arr.toList.map(s => List(s("channel").strOpt, s("format").strOpt.filter(_.nonEmpty)).flatten.mkString(" / ")).distinct
      DetectedPayment(r.getString(1), r.getString(2), r.getLong(3), opt(r, 4), opt(r, 5), r.getString(6), opt(r, 7), r.getString(8), sources,
        r.getBoolean(10), opt(r, 11), opt(r, 12), opt(r, 13), Option(r.getObject(14)).map(_ => r.getDouble(14)), opt(r, 15)))

  def overview(t: String): IntakeOverview =
    Schema.migrate()
    IntakeOverview(settings(t), channels(t), messages(t), payments(t),
      rows("""SELECT coalesce(c.status, 'unmatched_case'), count(*)::int FROM detected_payments d LEFT JOIN cases c ON c.tenant_id = d.tenant_id AND c.payment_ref = d.payment_ref
              WHERE d.tenant_id=? GROUP BY 1 ORDER BY 1""", t)(r => StatusCount(r.getString(1), r.getInt(2))))

  def audit(tenant: Option[String], q: Map[String, String]): List[AuditRow] =
    Schema.migrate()
    val where = List.newBuilder[String]; val ps = List.newBuilder[Any]
    tenant.orElse(q.get("tenant").filter(_.nonEmpty)).foreach { t => where += "tenant_id = ?"; ps += t }
    q.get("subject").filter(_.nonEmpty).foreach { s => where += "subject = ?"; ps += s }
    q.get("action").filter(_.nonEmpty).foreach { a => where += "action LIKE ?"; ps += a.replace("%", "") + "%" }
    q.get("actor").filter(_.nonEmpty).foreach { a => where += "actor ILIKE ?"; ps += "%" + a.replace("%", "") + "%" }
    val limit = q.get("limit").flatMap(_.toIntOption).filter(n => n > 0 && n <= 1000).getOrElse(200)
    val w = where.result()
    rows(s"""SELECT id, to_char(at, 'YYYY-MM-DD HH24:MI:SS'), tenant_id, actor, action, subject, details::text, before::text, after::text
             FROM audit_log ${if w.isEmpty then "" else w.mkString("WHERE ", " AND ", "")} ORDER BY id DESC LIMIT $limit""", ps.result()*)(r =>
      AuditRow(r.getLong(1), r.getString(2), opt(r, 3), r.getString(4), r.getString(5), opt(r, 6), r.getString(7), opt(r, 8), opt(r, 9)))
