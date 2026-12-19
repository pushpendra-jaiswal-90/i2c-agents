package gateway

import com.sun.net.httpserver.{HttpExchange, HttpServer}
import java.net.{InetSocketAddress, URI}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.sql.DriverManager
import java.time.Duration
import java.util.concurrent.Executors
import scala.jdk.CollectionConverters.*
import scala.util.{Try, Using}

/** MCP gateway: every agent -> tool call passes here.
  * Checks the agent's tool scope and the approval gate, writes the run trace,
  * then forwards the MCP request unchanged to the upstream server.
  */
object Gateway:
  private val upstreams: Map[String, String] =
    sys.env.getOrElse("UPSTREAMS", "").split(",").filter(_.contains("=")).map { kv =>
      val Array(k, v) = kv.split("=", 2); k.trim -> v.trim
    }.toMap
  private val policyText = scala.io.Source.fromFile(sys.env.getOrElse("POLICY_FILE", "policy.json")).mkString
  private val policy = Policy.fromJson(policyText)
  private val startedAt = java.time.Instant.now()

  /** Can each upstream MCP server be reached? Any HTTP answer counts as up (a bare GET on /mcp is not a valid MCP call). */
  private def probeUpstreams(): String =
    val client = java.net.http.HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(2)).build()
    val results = upstreams.toList.sortBy(_._1).map { (name, url) =>
      val t0 = System.nanoTime()
      val status = Try(client.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(url)).timeout(java.time.Duration.ofSeconds(3)).GET().build(),
        java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode())
      ujson.Obj("name" -> name, "url" -> url, "up" -> status.isSuccess, "httpStatus" -> status.map(n => ujson.Num(n)).getOrElse(ujson.Null),
        "latencyMs" -> ujson.Num(((System.nanoTime() - t0) / 1000000).toDouble), "error" -> status.failed.map(e => ujson.Str(String.valueOf(e.getMessage))).getOrElse(ujson.Null))
    }
    ujson.write(ujson.Obj("startedAt" -> startedAt.toString, "upstreams" -> ujson.Arr.from(results)))
  private val dbUrl  = sys.env.getOrElse("DATABASE_URL", "jdbc:postgresql://localhost:5432/i2c")
  private val dbUser = sys.env.getOrElse("DB_USER", "i2c")
  private val dbPass = sys.env.getOrElse("DB_PASSWORD", "i2c")
  private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

  // Headers the JDK client sets itself, plus hop-by-hop and gateway-only headers.
  private val dropRequest = Set("host", "connection", "content-length", "expect", "upgrade", "transfer-encoding",
    "keep-alive", "te", "trailer", "http2-settings", "x-agent-id", "x-run-id", "x-tenant-id")
  private val dropResponse = Set("content-length", "transfer-encoding", "connection", "keep-alive", ":status")

  private def approvalOk(server: String, args: ujson.Value)(token: String, currency: String, amount: Long): Boolean =
    Try(Using.resource(DriverManager.getConnection(dbUrl, dbUser, dbPass)) { c =>
      val (subject, field) = server match
        case "erp-ap" => ("SELECT run_id FROM payment_runs WHERE tenant_id=? AND run_id=?", "run_id")
        case "erp-ar" => ("SELECT case_id FROM cases WHERE tenant_id=? AND payment_ref=?", "payment_ref")
        case _ => throw IllegalArgumentException("Unsupported approval subject")
      val ps = c.prepareStatement(s"SELECT 1 FROM approvals WHERE token = ? AND currency = ? AND amount_cents = ? AND subject IN ($subject)")
      ps.setString(4, args("tenant_id").str)
      ps.setString(5, args(field).str)
      ps.setString(1, token); ps.setString(2, currency); ps.setLong(3, amount)
      ps.executeQuery().next()
    }).getOrElse(false)

  private def trace(run: Option[String], agent: Option[String], tenant: Option[String], server: String, method: String, tool: Option[String],
                    args: Option[ujson.Value], decision: String, reason: Option[String], status: Int, ms: Long): Unit =
    Try(Using.resource(DriverManager.getConnection(dbUrl, dbUser, dbPass)) { c =>
      val ps = c.prepareStatement("INSERT INTO run_trace(run_id, agent, tenant_id, server, method, tool, arguments, decision, reason, http_status, latency_ms) VALUES (?,?,?,?,?,?,?::jsonb,?,?,?,?)")
      ps.setString(1, run.orNull); ps.setString(2, agent.orNull); ps.setString(3, tenant.orNull); ps.setString(4, server); ps.setString(5, method)
      ps.setString(6, tool.orNull); ps.setString(7, args.map(a => ujson.Obj.from(a.obj.filterNot(_._1 == "approval_token")).render()).orNull); ps.setString(8, decision)
      ps.setString(9, reason.orNull); ps.setInt(10, status); ps.setInt(11, ms.toInt)
      ps.executeUpdate()
    }).failed.foreach(e => System.err.println(s"trace write failed: ${e.getMessage}"))

  private def respond(ex: HttpExchange, status: Int, body: Array[Byte], contentType: String): Unit =
    ex.getResponseHeaders.set("Content-Type", contentType)
    ex.sendResponseHeaders(status, if body.isEmpty then -1 else body.length)
    if body.nonEmpty then Using.resource(ex.getResponseBody)(_.write(body))
    ex.close()

  private def jsonRpcError(id: ujson.Value, code: String, message: String): Array[Byte] =
    ujson.Obj("jsonrpc" -> "2.0", "id" -> id,
      "error" -> ujson.Obj("code" -> -32003, "message" -> s"$code: $message", "data" -> ujson.Obj("reason" -> code)))
      .render().getBytes("UTF-8")

  /** Hide tools the agent may not call from tools/list, so least privilege shows up in discovery too. */
  private def filterToolList(agent: Option[String], server: String, body: Array[Byte]): Array[Byte] =
    Try {
      val j = ujson.read(body)
      val allowed = agent.flatMap(policy.allow.get).getOrElse(Set.empty)
      j("result")("tools") = ujson.Arr(j("result")("tools").arr.filter(t => allowed.contains(s"$server/${t("name").str}")).toSeq*)
      j.render().getBytes("UTF-8")
    }.getOrElse(body)

  def handle(ex: HttpExchange): Unit =
    val started = System.nanoTime()
    val path = ex.getRequestURI.getPath.stripPrefix("/mcp/").stripSuffix("/")
    val agent = Option(ex.getRequestHeaders.getFirst("X-Agent-Id"))
    val run = Option(ex.getRequestHeaders.getFirst("X-Run-Id"))
    val tenant = Option(ex.getRequestHeaders.getFirst("X-Tenant-Id"))
    upstreams.get(path) match
      case None => respond(ex, 404, s"""{"error":"unknown_server","server":"$path"}""".getBytes, "application/json")
      case Some(url) =>
        val body = ex.getRequestBody.readAllBytes()
        val msg = Try(ujson.read(body)).toOption
        val method = msg.flatMap(_.objOpt).flatMap(_.get("method")).flatMap(_.strOpt).getOrElse("")
        val isCall = method == "tools/call"
        val tool = if isCall then msg.flatMap(m => Try(m("params")("name").str).toOption) else None
        val args = if isCall then msg.flatMap(m => Try(m("params")("arguments")).toOption) else None
        val id = msg.flatMap(m => Try(m("id")).toOption).getOrElse(ujson.Null)

        val decision =
          if isCall then policy.decide(agent, tenant, path, tool.getOrElse(""), args.getOrElse(ujson.Obj()), approvalOk(path, args.getOrElse(ujson.Obj())))
          else Decision.Allow

        decision match
          case Decision.Block(code, message) =>
            trace(run, agent, tenant, path, method, tool, args, "blocked", Some(code), 200, (System.nanoTime() - started) / 1000000)
            respond(ex, 200, jsonRpcError(id, code, message), "application/json")
          case Decision.Allow =>
            val req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(60))
            ex.getRequestHeaders.asScala.foreach { (k, vs) =>
              if !dropRequest.contains(k.toLowerCase) then vs.asScala.foreach(v => req.header(k, v))
            }
            req.method(ex.getRequestMethod,
              if body.isEmpty then HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofByteArray(body))
            val resp = Try(client.send(req.build(), HttpResponse.BodyHandlers.ofByteArray()))
            resp.fold(
              err =>
                trace(run, agent, tenant, path, method, tool, args, "allowed", Some(s"upstream_unreachable: ${err.getMessage}"), 502, (System.nanoTime() - started) / 1000000)
                respond(ex, 502, s"""{"error":"upstream_unreachable","server":"$path"}""".getBytes, "application/json"),
              r =>
                r.headers().map().asScala.foreach { (k, vs) =>
                  if !dropResponse.contains(k.toLowerCase) then vs.asScala.foreach(v => ex.getResponseHeaders.add(k, v))
                }
                val ct = r.headers().firstValue("content-type").orElse("application/json")
                val out = if method == "tools/list" && ct.startsWith("application/json") then filterToolList(agent, path, r.body()) else r.body()
                if isCall then trace(run, agent, tenant, path, method, tool, args, "allowed", None, r.statusCode(), (System.nanoTime() - started) / 1000000)
                respond(ex, r.statusCode(), out, ct)
            )

  def main(args: Array[String]): Unit =
    val port = sys.env.getOrElse("PORT", "8080").toInt
    val server = HttpServer.create(InetSocketAddress(port), 0)
    server.createContext("/mcp/", ex => Try(handle(ex)).failed.foreach { e =>
      System.err.println(s"gateway error: $e"); Try(respond(ex, 500, Array.emptyByteArray, "text/plain"))
    })
    server.createContext("/health", ex => respond(ex, 200, "ok".getBytes, "text/plain"))
    // read-only, for the admin console: the policy this gateway enforces, and whether each upstream answers
    server.createContext("/admin/policy", ex => respond(ex, 200, policyText.getBytes("UTF-8"), "application/json"))
    server.createContext("/admin/upstreams", ex => respond(ex, 200, probeUpstreams().getBytes("UTF-8"), "application/json"))
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor())
    server.start()
    println(s"MCP gateway on :$port, upstreams: ${upstreams.keys.mkString(", ")}")
