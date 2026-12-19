package i2c.agents

import io.modelcontextprotocol.json.McpJsonDefaults
import io.modelcontextprotocol.modern.McpSchema.{Implementation, TextContent}
import io.modelcontextprotocol.modern.client.{McpClient, McpSyncClient}
import io.modelcontextprotocol.modern.client.transport.{HttpClientMcpTransport, McpHttpRequestCustomizer}
import java.time.Duration
import scala.jdk.CollectionConverters.*

/** A tool or the gateway said no. `code` is machine-readable (e.g. approval_required, tenant_mismatch). */
final case class ToolError(code: String, message: String) extends Exception(s"$code: $message")

object Config:
  val gatewayUrl: String  = sys.env.getOrElse("GATEWAY_URL", "http://localhost:8080")
  val databaseUrl: String = sys.env.getOrElse("DATABASE_URL", "jdbc:postgresql://localhost:5432/i2c")
  val dbUser: String      = sys.env.getOrElse("DB_USER", "i2c")
  val dbPassword: String  = sys.env.getOrElse("DB_PASSWORD", "i2c")
  val dataDir: String     = sys.env.getOrElse("DATA_DIR", "./data")
  val llmModel: String    = sys.env.getOrElse("LLM_MODEL", "claude-opus-5-5")
  def demo: Boolean       = sys.env.get("I2C_DEMO").contains("true")
  // Code decides; these are the agent's own thresholds. Money thresholds live in the gateway policy.
  val minConfidenceToPost = 0.90
  val autoPostTypes = Set("clean", "short_pay", "partial", "tds_withheld", "bank_charges")

/** MCP access for one agent run: one client per server, all through the gateway, which knows the
  * agent by X-Agent-Id and the tenant by X-Tenant-Id. */
final class Mcp(agentId: String, runId: String, tenant: String):
  private val mapper = McpJsonDefaults.getMapper()
  private val clients = scala.collection.mutable.Map.empty[String, McpSyncClient]

  private def client(server: String): McpSyncClient = clients.getOrElseUpdate(server, {
    val headers = McpHttpRequestCustomizer.fromSync((_, h, _) => {
      h.set("X-Agent-Id", agentId); h.set("X-Run-Id", runId); h.set("X-Tenant-Id", tenant); ()
    })
    val transport = HttpClientMcpTransport.builder(s"${Config.gatewayUrl}/mcp/$server")
      .connectTimeout(Duration.ofSeconds(10)).requestCustomizer(headers).build()
    McpClient.sync(transport).clientInfo(Implementation(agentId, agentId, "0.2.0", null, null, null))
      .callTimeout(Duration.ofSeconds(120)).build()
  })

  private val codeRe = """([a-z][a-z_]+):\s""".r

  def call(server: String, tool: String, args: ujson.Obj = ujson.Obj()): ujson.Value =
    val jargs = mapper.readValue(args.render(), classOf[java.util.Map[String, Object]])
    val result =
      try client(server).tool(tool).arguments(jargs).call()
      catch
        case e: ToolError => throw e
        case e: Exception =>
          // The gateway blocks with a JSON-RPC error whose message starts with the reason code.
          val msg = Iterator.iterate[Throwable](e)(_.getCause).takeWhile(_ != null).map(t => String.valueOf(t.getMessage)).mkString(" | ")
          val code = codeRe.findFirstMatchIn(msg).map(_.group(1)).filter(c => c.contains("_") || c == "blocked").getOrElse("mcp_error")
          throw ToolError(code, msg)
    if Option(result.isError()).exists(_.booleanValue) then
      val text = result.content().asScala.collect { case t: TextContent => t.text() }.mkString
      val err = scala.util.Try(ujson.read(text)).toOption
      throw ToolError(err.flatMap(_.obj.get("error")).map(_.str).getOrElse("tool_error"), err.flatMap(_.obj.get("message")).map(_.str).getOrElse(text))
    Option(result.structuredContent()) match
      case Some(sc) => ujson.read(mapper.writeValueAsString(sc))
      case None =>
        val text = result.content().asScala.collect { case t: TextContent => t.text() }.mkString
        scala.util.Try(ujson.read(text)).getOrElse(ujson.Obj("text" -> text))
