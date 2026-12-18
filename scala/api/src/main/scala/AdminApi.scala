package i2c.server

import i2c.agents.{Config, Db, Synth}
import i2c.api.*
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.sql.ResultSet
import java.time.Duration

/** Cross-tenant administration: tenants at a glance, service health, the gateway's policy, the audit trail of every tool
  * call, agent activity, approvals, and synthetic test data. Every route needs the ADMIN_TOKEN (header X-Admin-Token);
  * without ADMIN_TOKEN set, the admin API is off. Read-only except synthetic data, which can only target synth-* tenants. */
object AdminApi:
  import Api.HttpError

  private val token: Option[String] = sys.env.get("ADMIN_TOKEN").map(_.trim).filter(_.nonEmpty)

  def authorize(supplied: Option[String]): Unit = token match
    case None => throw HttpError(403, "admin_disabled", "set ADMIN_TOKEN on the API service to use the admin console")
    case Some(t) =>
      val ok = supplied.exists(g => java.security.MessageDigest.isEqual(g.getBytes("UTF-8"), t.getBytes("UTF-8")))
      if !ok then throw HttpError(401, "admin_token", "missing or wrong admin token")

  private def rows[T](sql: String, params: Any*)(f: ResultSet => T): List[T] = Db.use(c => Db.rows(c, sql, params*)(f))
  private def opt(r: ResultSet, i: Int): Option[String] = Option(r.getString(i))
  private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
  private def get(url: String): (Int, String) =
    val r = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(8)).GET().build(), HttpResponse.BodyHandlers.ofString())
    (r.statusCode(), r.body())

  def overview(): List[TenantOverview] =
    Api.tenants().map { t =>
      def n(sql: String) = rows(sql, t.id)(_.getInt(1)).head
      val att = scala.util.Try(Insights.attention(t.id)).toOption
      def sev(s: String) = att.map(_.groups.filter(_.severity == s).map(_.count).sum).getOrElse(0)
      TenantOverview(t, n("SELECT count(*) FROM customers WHERE tenant_id=?"), n("SELECT count(*) FROM invoices WHERE tenant_id=?"),
        rows("SELECT currency, sum(open_cents) FROM invoices WHERE tenant_id=? AND open_cents > 0 GROUP BY 1 ORDER BY 1", t.id)(r => Amount(r.getString(1), r.getLong(2))),
        rows("SELECT status, count(*) FROM cases WHERE tenant_id=? GROUP BY 1 ORDER BY 1", t.id)(r => StatusCount(r.getString(1), r.getInt(2))),
        n("SELECT count(*) FROM orders WHERE tenant_id=? AND status IN ('pending_credit','held','prepay_requested')"),
        sev("critical"), sev("high"),
        rows("SELECT max(as_of)::text FROM risk_scores WHERE tenant_id=?", t.id)(opt(_, 1)).headOption.flatten,
        rows("SELECT to_char(max(created_at), 'YYYY-MM-DD HH24:MI') FROM run_trace WHERE tenant_id=?", t.id)(opt(_, 1)).headOption.flatten,
        n("SELECT count(*) FROM tenant_bank_accounts WHERE tenant_id=?"))
    }

  def health(): Health =
    def timed(name: String, url: String)(check: => String): ServiceStatus =
      val t0 = System.nanoTime()
      scala.util.Try(check) match
        case scala.util.Success(d) => ServiceStatus(name, url, up = true, d, (System.nanoTime() - t0) / 1000000)
        case scala.util.Failure(e) => ServiceStatus(name, url, up = false, String.valueOf(e.getMessage), (System.nanoTime() - t0) / 1000000)
    val db = timed("postgres", Config.databaseUrl.replaceAll("password=[^&]*", "password=***")) {
      rows("SELECT version()")(_.getString(1)).head.takeWhile(_ != ',')
    }
    val gw = timed("gateway", Config.gatewayUrl) {
      val (s, b) = get(s"${Config.gatewayUrl}/health"); if s != 200 then sys.error(s"HTTP $s") else b.trim
    }
    val upstreams = scala.util.Try {
      val (_, b) = get(s"${Config.gatewayUrl}/admin/upstreams")
      ujson.read(b)("upstreams").arr.toList.map { u =>
        ServiceStatus(u("name").str, u("url").str, u("up").bool,
          if u("up").bool then s"HTTP ${u("httpStatus").num.toInt}" else u("error").strOpt.getOrElse("unreachable"), (u("latencyMs") match { case ujson.Str(s) => s.toLong; case v => v.num.toLong }))
      }
    }.getOrElse(Nil)
    val inbox = java.nio.file.Path.of(Config.dataDir, "inbox")
    val data = timed("data directory", Config.dataDir) {
      if !java.nio.file.Files.isDirectory(java.nio.file.Path.of(Config.dataDir)) then sys.error("missing")
      val files = Option(inbox.toFile.listFiles()).toList.flatten.flatMap(d => Option(d.listFiles()).toList.flatten).count(_.isFile)
      s"$files bank file(s) in inboxes"
    }
    Health(List(ServiceStatus("api", "self", up = true, s"up since ${Api.startedAt}", 0), db, gw) ++ upstreams :+ data,
      java.time.Instant.now().toString.take(19).replace('T', ' '))

  def policy(): PolicyView =
    val (s, b) = scala.util.Try(get(s"${Config.gatewayUrl}/admin/policy")).getOrElse(throw HttpError(502, "gateway_unreachable", "cannot reach the gateway"))
    if s != 200 then throw HttpError(502, "gateway_policy", s"gateway answered HTTP $s")
    val j = ujson.read(b)
    val thresholds = j.obj.get("approval_thresholds").map(_.obj.toList.map((k, v) => Amount(k, v.num.toLong))).getOrElse(Nil).sortBy(_.currency)
    // approval rules are per tool (write_tools), the same way the gateway's Policy reads them
    val writeTools: Map[String, Boolean] = j.obj.get("write_tools").map(_.obj.toMap.map((k, v) => k -> v.obj.get("always_approve").flatMap(_.boolOpt).getOrElse(false))).getOrElse(Map.empty)
    val agents = j.obj.get("agents").map(_.obj.toList.map { (name, a) =>
      val allow = a.obj.get("allow").map(_.arr.map(_.str).toList).getOrElse(Nil)
      AgentPolicy(name, allow, allow.filter(t => writeTools.get(t).contains(true)), allow.filter(t => writeTools.get(t).contains(false)))
    }).getOrElse(Nil).sortBy(_.agent)
    PolicyView(thresholds, agents, "scala/gateway/policy.json, as loaded by the running gateway (edit the file and restart the gateway to change it)")

  def trace(q: Map[String, String]): List[TraceRow] =
    val where = List.newBuilder[String]; val ps = List.newBuilder[Any]
    for (k, col) <- List("tenant" -> "tenant_id", "agent" -> "agent", "decision" -> "decision", "run" -> "run_id", "tool" -> "tool")
        v <- q.get(k).map(_.trim).filter(_.nonEmpty) do { where += s"$col = ?"; ps += v }
    if q.get("problems").contains("1") then where += "(decision <> 'allowed' OR http_status >= 400)"
    val limit = q.get("limit").flatMap(_.toIntOption).filter(n => n > 0 && n <= 1000).getOrElse(200)
    val w = where.result()
    rows(s"""SELECT id, to_char(created_at, 'YYYY-MM-DD HH24:MI:SS'), run_id, agent, tenant_id, server, tool, decision, reason, http_status, latency_ms,
                    left(arguments::text, 2000)
             FROM run_trace ${if w.isEmpty then "" else w.mkString("WHERE ", " AND ", "")} ORDER BY id DESC LIMIT $limit""", ps.result()*)(r =>
      TraceRow(r.getLong(1), r.getString(2), opt(r, 3), opt(r, 4), opt(r, 5), r.getString(6), opt(r, 7), r.getString(8), opt(r, 9),
        Option(r.getObject(10)).map(_ => r.getInt(10)), Option(r.getObject(11)).map(_ => r.getInt(11)), opt(r, 12)))

  def activity(q: Map[String, String]): List[AgentActivity] =
    val hours = q.get("hours").flatMap(_.toIntOption).filter(h => h > 0 && h <= 24 * 90).getOrElse(24)
    rows(s"""SELECT coalesce(agent, '?'), coalesce(tenant_id, '-'), count(*),
                    count(*) FILTER (WHERE decision = 'blocked' AND reason NOT LIKE 'approval_required%'),
                    count(*) FILTER (WHERE reason LIKE 'approval_required%'),
                    count(*) FILTER (WHERE http_status >= 400),
                    coalesce(avg(latency_ms), 0), coalesce(percentile_cont(0.95) WITHIN GROUP (ORDER BY latency_ms), 0),
                    to_char(max(created_at), 'YYYY-MM-DD HH24:MI')
             FROM run_trace WHERE created_at > now() - interval '$hours hours' GROUP BY 1, 2 ORDER BY 3 DESC""")(r =>
      AgentActivity(r.getString(1), r.getString(2), r.getInt(3), r.getInt(4), r.getInt(5), r.getInt(6), r.getDouble(7), r.getDouble(8), r.getString(9)))

  def approvals(q: Map[String, String]): List[ApprovalRow] =
    val limit = q.get("limit").flatMap(_.toIntOption).filter(n => n > 0 && n <= 1000).getOrElse(100)
    rows(s"SELECT subject, approver, currency, amount_cents, to_char(created_at, 'YYYY-MM-DD HH24:MI') FROM approvals ORDER BY created_at DESC LIMIT $limit")(r =>
      ApprovalRow(r.getString(1), r.getString(2), r.getString(3), r.getLong(4), r.getString(5)))

  def synth(req: SynthRequest): ActionResult =
    val errors = Admin.checkSynth(req)
    if errors.nonEmpty then throw HttpError(400, "invalid", errors.mkString("; "))
    // a real tenant can never be overwritten: synth-* ids only, and only if the tenant is new or was made by the generator
    if Api.tenants().exists(_.id == req.tenant) && rows("SELECT 1 FROM synth_labels WHERE tenant_id=? LIMIT 1", req.tenant)(_.getInt(1)).isEmpty then
      throw HttpError(409, "not_synthetic", s"${req.tenant} exists and was not made by the generator; it will not be replaced")
    val d = Synth.Opts()
    Api.action(req.tenant)(Synth.run(d.copy(tenant = req.tenant, customers = req.customers, months = req.months, receipts = req.receipts, seed = req.seed)))

  def route(method: String, rest: List[String], body: => String, q: Map[String, String]): (Int, String) =
    import upickle.default.{read, write, ReadWriter}
    def ok[T: ReadWriter](v: T) = (200, write(v))
    (method, rest) match
      case ("GET", List("tenants")) => ok(overview())
      case ("GET", List("health")) => ok(health())
      case ("GET", List("policy")) => ok(policy())
      case ("GET", List("trace")) => ok(trace(q))
      case ("GET", List("activity")) => ok(activity(q))
      case ("GET", List("approvals")) => ok(approvals(q))
      case ("POST", List("synth")) => ok(synth(read[SynthRequest](body)))
      case _ => throw HttpError(404, "not_found", s"$method /api/admin/${rest.mkString("/")}")
