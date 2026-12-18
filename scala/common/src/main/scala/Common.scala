package i2c.common

// Shared by the Scala MCP servers (erp-ar, erp-ap): database access, tool helpers, the HTTP host.
// Built on the official Java MCP SDK (2026-07-28 protocol), served by Jetty.

import io.modelcontextprotocol.json.McpJsonDefaults
import io.modelcontextprotocol.modern.McpSchema.*
import io.modelcontextprotocol.modern.server.{McpRequestContext, McpServer, McpSyncResponse}
import io.modelcontextprotocol.modern.server.feature.{McpSyncTool, McpSyncToolRepository, ToolsFeature, ToolsPage}
import io.modelcontextprotocol.modern.server.transport.HttpServletMcpTransport
import org.eclipse.jetty.ee10.servlet.{ServletContextHandler, ServletHolder}
import org.eclipse.jetty.server.Server
import java.sql.{Connection, DriverManager, PreparedStatement, ResultSet}
import java.util.{List as JList, Map as JMap}
import scala.jdk.CollectionConverters.*
import scala.util.Using

object Db:
  private val url  = sys.env.getOrElse("DATABASE_URL", "jdbc:postgresql://localhost:5432/i2c")
  private val user = sys.env.getOrElse("DB_USER", "i2c")
  private val pass = sys.env.getOrElse("DB_PASSWORD", "i2c")
  def conn(): Connection = DriverManager.getConnection(url, user, pass)

  /** Prepare with positional parameters. */
  def ps(c: Connection, sql: String, params: Any*): PreparedStatement =
    val p = c.prepareStatement(sql)
    params.zipWithIndex.foreach { (v, i) =>
      v match
        case null          => p.setObject(i + 1, null)
        case None          => p.setObject(i + 1, null)
        case Some(x)       => p.setObject(i + 1, x)
        case l: Long       => p.setLong(i + 1, l)
        case n: Int        => p.setInt(i + 1, n)
        case b: Boolean    => p.setBoolean(i + 1, b)
        case d: java.time.LocalDate => p.setObject(i + 1, d)
        case other         => p.setString(i + 1, other.toString)
    }
    p

  def rows[T](rs: ResultSet)(f: ResultSet => T): List[T] =
    Iterator.continually(rs).takeWhile(_.next()).map(f).toList

  def tx[T](f: Connection => T): T =
    Using.resource(conn()) { c =>
      c.setAutoCommit(false)
      try
        val r = f(c)
        c.commit()
        r
      catch case e: Throwable => { c.rollback(); throw e }
    }

/** A failure the agent can act on: a stable code plus a human sentence. */
final case class ToolError(code: String, message: String) extends Exception(s"$code: $message")

object Tools:
  val json = McpJsonDefaults.getMapper()

  def schema(props: (String, Any)*)(required: String*): JMap[String, Object] =
    JMap.of("type", "object",
      "properties", props.toMap.asJava.asInstanceOf[JMap[String, Object]],
      "required", JList.copyOf(required.asJava),
      "additionalProperties", java.lang.Boolean.FALSE)

  def str  = JMap.of("type", "string")
  def int  = JMap.of("type", "integer")
  def bool = JMap.of("type", "boolean")
  def obj  = JMap.of("type", "object")
  def arr(items: Object) = JMap.of("type", "array", "items", items)
  def strOrNull = JMap.of("type", JList.of("string", "null"))

  private def ok(value: Object): McpSyncResponse[CallToolOutcome] =
    McpSyncResponse.result(CallToolResult.builder()
      .addContent(TextContent.builder(json.writeValueAsString(value)).build())
      .structuredContent(value).build())

  private def fail(e: ToolError): McpSyncResponse[CallToolOutcome] =
    McpSyncResponse.result(CallToolResult.builder()
      .addContent(TextContent.builder(json.writeValueAsString(JMap.of("error", e.code, "message", e.message))).build())
      .isError(true).build())

  def guarded(f: => Object): McpSyncResponse[CallToolOutcome] =
    try ok(f) catch
      case e: ToolError => fail(e)
      case e: Exception => fail(ToolError("internal_error", String.valueOf(e.getMessage)))

  /** Define a tool: name, description, input schema, handler over the argument map. */
  def tool(name: String, description: String, input: JMap[String, Object])(f: Args => Object): McpSyncTool =
    McpSyncTool.of(Tool.builder(name, input).description(description).build(),
      (_: McpRequestContext, req: CallToolRequest) => guarded(f(Args(Option(req.arguments()).getOrElse(JMap.of())))))

  def serve(name: String, title: String, tools: List[McpSyncTool]): Unit =
    val port = sys.env.getOrElse("PORT", "8000").toInt
    val repo = new McpSyncToolRepository:
      def list(ctx: McpRequestContext, cursor: String): ToolsPage = ToolsPage.of(JList.copyOf(tools.map(_.definition()).asJava))
      def find(ctx: McpRequestContext, n: String): McpSyncTool = tools.find(_.definition().name() == n).orNull
    val mcp = McpServer.builder()
      .serverInfo(Implementation(name, title, "0.2.0", null, null, null))
      .feature(ToolsFeature.ofSync(repo))
      .build()
    val transport = HttpServletMcpTransport.builder(mcp).endpoint("/mcp").build()
    val server = Server(port)
    val ctx = ServletContextHandler()
    ctx.setContextPath("/")
    val holder = ServletHolder(transport)
    holder.setAsyncSupported(true)
    ctx.addServlet(holder, "/mcp")
    ctx.addServlet(ServletHolder(new jakarta.servlet.http.HttpServlet:
      override def doGet(q: jakarta.servlet.http.HttpServletRequest, r: jakarta.servlet.http.HttpServletResponse): Unit =
        r.getWriter.write("ok")), "/health")
    server.setHandler(ctx)
    server.start()
    println(s"$name MCP server listening on :$port/mcp")
    server.join()

/** Typed access to tool arguments, with errors the agent can act on. */
final case class Args(m: JMap[String, Object]):
  def has(k: String): Boolean = m.containsKey(k) && m.get(k) != null
  def str(k: String): String = Option(m.get(k)).map(_.toString).getOrElse(throw ToolError("missing_argument", s"$k is required"))
  def strOpt(k: String): Option[String] = Option(m.get(k)).map(_.toString).filter(_.nonEmpty)
  def long(k: String): Long = Args.toLong(Option(m.get(k)).getOrElse(throw ToolError("missing_argument", s"$k is required")))
  def bool(k: String): Boolean = Option(m.get(k)).contains(java.lang.Boolean.TRUE)
  def list(k: String): List[Args] =
    Option(m.get(k)).map(_.asInstanceOf[JList[JMap[String, Object]]].asScala.toList.map(Args(_))).getOrElse(throw ToolError("missing_argument", s"$k is required"))
  def strList(k: String): List[String] = Option(m.get(k)).map(_.asInstanceOf[JList[Object]].asScala.toList.map(_.toString)).getOrElse(Nil)
  def tenant: String = str("tenant_id")

object Args:
  def toLong(v: Any): Long = v match
    case n: java.lang.Number => n.longValue()
    case other => throw ToolError("invalid_argument", s"expected a number, got $other")

/** Per-tenant document templates, shared by erp-ar (invoices) and erp-ap (payment advices). */
object Templates:
  import Tools.*
  def tools(docTypes: Set[String]): List[McpSyncTool] = List(
    tool("get_document_template",
      s"The tenant's active template for a document type (${docTypes.mkString(", ")}). Returns template=null when the tenant uses the default.",
      schema("tenant_id" -> str, "doc_type" -> str)("tenant_id", "doc_type")) { a =>
      val dt = a.str("doc_type")
      if !docTypes.contains(dt) then throw ToolError("unknown_doc_type", s"$dt is not served here (${docTypes.mkString(", ")})")
      Using.resource(Db.conn()) { c =>
        val rs = Db.ps(c, "SELECT version, body FROM document_templates WHERE tenant_id=? AND doc_type=? AND active", a.tenant, dt).executeQuery()
        if rs.next() then JMap.of("tenant_id", a.tenant, "doc_type", dt, "version", Int.box(rs.getInt(1)), "template", rs.getString(2))
        else { val m = new java.util.HashMap[String, Object](); m.put("tenant_id", a.tenant); m.put("doc_type", dt); m.put("template", null); m }
      }
    },
    tool("put_document_template",
      "Store a new version of the tenant's template for a document type, and make it active. Check it first with documents/check_template; " +
        "pass the result as checked=true. Earlier versions are kept for audit and rollback.",
      schema("tenant_id" -> str, "doc_type" -> str, "body" -> str, "checked" -> bool, "author" -> str)("tenant_id", "doc_type", "body", "checked", "author")) { a =>
      val dt = a.str("doc_type")
      if !docTypes.contains(dt) then throw ToolError("unknown_doc_type", s"$dt is not served here")
      if !a.bool("checked") then throw ToolError("template_not_checked", "run documents/check_template first and pass checked=true")
      Db.tx { c =>
        val rs = Db.ps(c, "SELECT coalesce(max(version),0)+1 FROM document_templates WHERE tenant_id=? AND doc_type=?", a.tenant, dt).executeQuery()
        rs.next(); val v = rs.getInt(1)
        Db.ps(c, "UPDATE document_templates SET active=false WHERE tenant_id=? AND doc_type=?", a.tenant, dt).executeUpdate()
        Db.ps(c, "INSERT INTO document_templates(tenant_id, doc_type, version, body, active, created_by) VALUES (?,?,?,?,true,?)",
          a.tenant, dt, v, a.str("body"), a.str("author")).executeUpdate()
        JMap.of("tenant_id", a.tenant, "doc_type", dt, "version", Int.box(v), "active", java.lang.Boolean.TRUE)
      }
    }
  )
