package i2c.server

import i2c.agents.{Audit, Db, Hashing, Intake, PaymentRequests, ToolError}
import i2c.api.*
import java.nio.charset.StandardCharsets.UTF_8

/** Payment requests, processor webhooks, the customer's pay page, manual settlement and the route checker.
  *   POST /api/collect/<tenant>/<processor>   processor webhooks, signed per processor (Razorpay, Stripe, Cashfree ...)
  *   GET  /api/pay/<tenant>/<token>           the customer's pay page (the token is the only key)
  *   /api/t/<tenant>/requests, /settle, /routes  the console */
object CollectApi:
  final case class WebhookAnswer(status: String, results: List[String]) derives upickle.default.ReadWriter

  private def rows[T](sql: String, params: Any*)(f: java.sql.ResultSet => T): List[T] = Db.use(c => Db.rows(c, sql, params*)(f))

  def webhook(t: String, processor: String, body: Array[Byte], header: String => Option[String], remote: Option[String]): (Int, WebhookAnswer) =
    PaymentRequests.migrate()
    val ch = rows("SELECT channel_id, signature, secret, enabled FROM intake_channels WHERE tenant_id=? AND kind='processor' AND profile=?", t, processor)(r =>
      (r.getString(1), r.getString(2), r.getString(3), r.getBoolean(4))).headOption
    ch match
      case None => throw Api.HttpError(404, "not_connected", s"$processor is not connected for $t")
      case Some((_, _, _, false)) => throw Api.HttpError(403, "channel_disabled", s"$processor is disabled for $t")
      case Some((channel, scheme, secret, true)) =>
        Intake.verify(scheme, secret, body, header, java.time.Instant.now().getEpochSecond) match
          case Some(reason) =>
            Audit.log(t, s"webhook:$channel", "intake.signature_failed", channel, ujson.Obj("reason" -> reason, "remote" -> remote.getOrElse(""), "bytes" -> body.length))
            throw Api.HttpError(401, "bad_signature", reason)
          case None =>
            val sha = Hashing.sha256(body)
            val prior = rows("SELECT id FROM intake_messages WHERE tenant_id=? AND channel_id=? AND sha256=? AND status='accepted' LIMIT 1", t, channel, sha)(_.getLong(1)).headOption
            prior match
              case Some(id) =>
                rows("INSERT INTO intake_messages(tenant_id, channel_id, sha256, bytes, format, profile, status, error, remote_addr) VALUES (?,?,?,?,?,?,'duplicate',?,?) RETURNING id",
                  t, channel, sha, body.length, "processor", processor, s"same content as message $id", remote)(_.getLong(1))
                (200, WebhookAnswer("duplicate", List(s"already received as message $id")))
              case None =>
                val text = String(body, UTF_8)
                val result =
                  try Right(Api.exclusive(t)(PaymentRequests.onProcessorWebhook(t, processor, text, s"webhook:$channel")))
                  catch case e: ToolError => Left(e.message.replaceAll("^[a-z_]+: ", ""))
                result match
                  case Left(err) =>
                    rows("INSERT INTO intake_messages(tenant_id, channel_id, sha256, bytes, format, profile, status, error, remote_addr) VALUES (?,?,?,?,?,?,'rejected',?,?) RETURNING id",
                      t, channel, sha, body.length, "processor", processor, err, remote)(_.getLong(1))
                    Audit.log(t, s"webhook:$channel", "intake.rejected", channel, ujson.Obj("processor" -> processor, "reason" -> err, "bytes" -> body.length))
                    (422, WebhookAnswer("rejected", List(err)))
                  case Right(lines) =>
                    rows("INSERT INTO intake_messages(tenant_id, channel_id, sha256, bytes, format, profile, status, payments, remote_addr) VALUES (?,?,?,?,?,?,'accepted',?,?) RETURNING id",
                      t, channel, sha, body.length, "processor", processor, lines.count(!_.startsWith("ignored")), remote)(_.getLong(1))
                    (200, WebhookAnswer("accepted", lines))

  def overview(t: String): CollectOverview = PaymentRequests.overview(t, PaymentRequests.processors(t))

  def detail(t: String, id: String): PaymentRequestDetail =
    PaymentRequests.detail(t, id, subject => IntakeApi.audit(Some(t), Map("subject" -> subject, "limit" -> "200")).reverse)

  def create(t: String, r: NewPaymentRequest): CreatedRequest =
    CollectRules.checkNew(r) match
      case Nil => Api.exclusive(t)(PaymentRequests.create(t, r))
      case errs => throw Api.HttpError(400, "invalid_request", errs.mkString(" "))

  def settle(t: String, m: ManualSettlement): ActionResult =
    CollectRules.checkManual(m) match
      case Nil => Api.action(t)(println(PaymentRequests.settleManually(t, m)))
      case errs => throw Api.HttpError(400, "invalid_settlement", errs.mkString(" "))

  def routes(t: String, q: RouteQuery): RouteAnswer =
    CollectRules.checkRoute(q) match
      case Nil => PaymentRequests.routes(t, q)
      case errs => throw Api.HttpError(400, "invalid_route_query", errs.mkString(" "))

  def pay(t: String, token: String): PublicPayPage =
    PaymentRequests.publicPage(t, token).getOrElse(throw Api.HttpError(404, "unknown_request", "this payment link is not valid"))

  def simulate(t: String, id: String, s: SimulateProcessor, apiUrl: String): ActionResult =
    // not under the tenant lock: the event comes back to our own webhook, which takes it
    val buf = java.io.ByteArrayOutputStream()
    val out = java.io.PrintStream(buf, true, UTF_8)
    val error =
      try { Console.withOut(out)(println(PaymentRequests.simulate(t, id, s.processor, s.kind, apiUrl))); None }
      catch
        case e: ToolError => Some(s"${e.code}: ${e.message}")
        case e: RuntimeException => Some(String.valueOf(e.getMessage))
    ActionResult(error.isEmpty, buf.toString(UTF_8).linesIterator.filter(_.nonEmpty).toList, error)
