package i2c.agents

import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.errors.{AnthropicIoException, AnthropicServiceException}
import com.anthropic.models.beta.AnthropicBeta
import com.anthropic.models.beta.messages.{BetaOutputConfig, MessageCreateParams}
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*

/** The one door to language models. Every model call in the product goes through `complete`, which:
  *
  *  - routes the task to a provider and model from the tenant's policy (`model.routes`), and only to providers the
  *    tenant allows (`model.providers_allowed`)
  *  - redacts contact and bank details (emails, phone numbers, account numbers, IFSC, IBAN, UPI ids, PAN) first
  *  - meters tokens per tenant and stops at the monthly token budget
  *  - trips a circuit breaker after repeated provider failures, and falls back: anthropic -> local -> template
  *  - records every call in model_calls
  *
  * "local" is any OpenAI-compatible endpoint at LOCAL_LLM_URL (Ollama, vLLM, llama.cpp server). With none configured
  * the deterministic template the caller passes is the local answer, so the product runs fully offline. */
object ModelGateway:
  final case class Result(text: String, provider: String, model: Option[String], outcome: String)

  // ---------- redaction ----------
  private val patterns: List[(String, scala.util.matching.Regex)] = List(
    "EMAIL" -> """[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""".r,
    "IBAN" -> """\b[A-Z]{2}\d{2}[A-Z0-9]{11,30}\b""".r,
    "IFSC" -> """\b[A-Z]{4}0[A-Z0-9]{6}\b""".r,
    "PAN" -> """\b[A-Z]{5}\d{4}[A-Z]\b""".r,
    "UPI" -> """\b[A-Za-z0-9.\-_]{2,}@[A-Za-z]{2,}\b""".r,
    "PHONE" -> """(?<![\w-])\+?\d[\d \-]{8,13}\d(?![\w-])""".r,
    "ACCOUNT" -> """\b\d{9,18}\b""".r)

  /** Replace contact and bank details with placeholders; returns the text and how many values were removed. */
  def redact(text: String): (String, Int) =
    patterns.foldLeft((text, 0)) { case ((t, n), (label, re)) =>
      val found = re.findAllIn(t).size
      (re.replaceAllIn(t, s"[$label]"), n + found)
    }

  // ---------- circuit breaker ----------
  private final case class Breaker(failures: Int, openUntil: Long)
  private val breakers = ConcurrentHashMap[String, Breaker]()
  private val failureLimit = 3
  private val coolOffMs = 60_000L
  private def open(provider: String): Boolean = Option(breakers.get(provider)).exists(_.openUntil > System.currentTimeMillis())
  private def failed(provider: String): Unit =
    breakers.compute(provider, (_, b) =>
      val n = Option(b).map(_.failures).getOrElse(0) + 1
      Breaker(n, if n >= failureLimit then System.currentTimeMillis() + coolOffMs else 0L))
  private def succeeded(provider: String): Unit = breakers.remove(provider)
  def breakerState(): Map[String, String] =
    Map("anthropic" -> (if open("anthropic") then "open" else "closed"), "local" -> (if open("local") then "open" else "closed"))

  // ---------- providers ----------
  private lazy val hasAnthropic = sys.env.get("ANTHROPIC_API_KEY").exists(_.nonEmpty) || sys.env.get("ANTHROPIC_AUTH_TOKEN").exists(_.nonEmpty)
  private lazy val anthropic = AnthropicOkHttpClient.fromEnv()
  private val localUrl = sys.env.get("LOCAL_LLM_URL").filter(_.nonEmpty).map(_.stripSuffix("/"))
  private val localModel = sys.env.getOrElse("LOCAL_LLM_MODEL", "llama3.1")
  private lazy val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

  private def callAnthropic(model: String, system: String, user: String, maxTokens: Long): (String, Int, Int) =
    val params = MessageCreateParams.builder()
      .model(model)
      .maxTokens(maxTokens)
      .system(system)
      .outputConfig(BetaOutputConfig.builder().effort(BetaOutputConfig.Effort.LOW).build())
      .addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01)
      .fallbacksDefault()
      .addUserMessage(user)
      .build()
    val resp = anthropic.beta().messages().create(params)
    if resp.stopReason().toScala.map(_.toString).contains("refusal") then throw RuntimeException("refused")
    val text = resp.content().asScala.flatMap(_.text().toScala).map(_.text()).mkString.trim
    val usage = resp.usage()
    (text, usage.inputTokens().toInt, usage.outputTokens().toInt)

  private def callLocal(system: String, user: String, maxTokens: Long): (String, Int, Int) =
    val url = localUrl.getOrElse(throw RuntimeException("no local model configured"))
    val body = ujson.Obj("model" -> localModel, "max_tokens" -> maxTokens, "temperature" -> 0,
      "messages" -> ujson.Arr(ujson.Obj("role" -> "system", "content" -> system), ujson.Obj("role" -> "user", "content" -> user)))
    val req = HttpRequest.newBuilder(URI.create(s"$url/v1/chat/completions")).timeout(Duration.ofSeconds(60))
      .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body.render())).build()
    val res = http.send(req, HttpResponse.BodyHandlers.ofString())
    if res.statusCode() != 200 then throw RuntimeException(s"local model HTTP ${res.statusCode()}")
    val j = ujson.read(res.body())
    val text = j("choices")(0)("message")("content").str.trim
    val u = j.obj.get("usage")
    (text, u.flatMap(_.obj.get("prompt_tokens")).map(_.num.toInt).getOrElse(0), u.flatMap(_.obj.get("completion_tokens")).map(_.num.toInt).getOrElse(0))

  // ---------- metering ----------
  def usedThisMonth(tenant: String): Long =
    Db.use(db => Db.rows(db, "SELECT coalesce(sum(input_tokens + output_tokens),0) FROM model_calls WHERE tenant_id=? AND at >= date_trunc('month', now())", tenant)(_.getLong(1))).head

  private def meter(tenant: String, task: String, provider: String, model: Option[String], in: Int, out: Int, ms: Long, outcome: String, redactions: Int): Unit =
    try Db.use(db => Db.exec(db, "INSERT INTO model_calls(tenant_id, task, provider, model, input_tokens, output_tokens, latency_ms, outcome, redactions) VALUES (?,?,?,?,?,?,?,?,?)",
      tenant, task, provider, model, in, out, ms.toInt, outcome, redactions))
    catch case e: Exception => println(s"  ! model call not metered: ${e.getMessage}")
    span(tenant, task, provider, model, in, out, ms, outcome, redactions)

  private lazy val tracer = io.opentelemetry.api.GlobalOpenTelemetry.getTracer("i2c.model-gateway")
  /** One OpenTelemetry span per model call, named and attributed by the GenAI semantic conventions. Prompts and
    * answers are never put on spans: only the task, the model, token counts, latency and the outcome. Without the
    * OpenTelemetry Java agent this is a no-op. */
  private def span(tenant: String, task: String, provider: String, model: Option[String], in: Int, out: Int, ms: Long, outcome: String, redactions: Int): Unit =
    try
      val end = java.time.Instant.now()
      val sp = tracer.spanBuilder(s"chat ${model.getOrElse(provider)}").setSpanKind(io.opentelemetry.api.trace.SpanKind.CLIENT)
        .setStartTimestamp(end.minusMillis(ms))
        .setAttribute("gen_ai.operation.name", "chat").setAttribute("gen_ai.provider.name", provider).setAttribute("gen_ai.system", provider)
        .setAttribute("gen_ai.request.model", model.getOrElse(provider))
        .setAttribute("gen_ai.usage.input_tokens", in.toLong).setAttribute("gen_ai.usage.output_tokens", out.toLong)
        .setAttribute("i2c.tenant", tenant).setAttribute("i2c.model_task", task).setAttribute("i2c.outcome", outcome)
        .setAttribute("i2c.redactions", redactions.toLong).startSpan()
      if outcome == "error" then sp.setStatus(io.opentelemetry.api.trace.StatusCode.ERROR)
      sp.`end`(end)
    catch case _: Throwable => ()

  /** Ask a model for `task`. `fallback` is the deterministic answer used when no provider may or can answer. Any text
    * returned must still be checked by the caller against the ledger before anything acts on it. */
  def complete(tenant: String, task: String, system: String, user: String, fallback: => String, maxTokens: Long = 1024L): Result =
    Platform.migrate()
    if !Policy.modelTasks.contains(task) then throw ToolError("unknown_model_task", task)
    val p = Policy.get(tenant)("model")
    val allowed = p("providers_allowed").arr.map(_.str).toSet
    val route = p("routes").obj.get(task).map(_.str).getOrElse("local")
    val (provider, model) = route.split(":", 2) match
      case Array(pr, m) => (pr, Some(m))
      case Array(pr) => (pr, None)
    val (clean, redactions) = if p("redact").bool then redact(user) else (user, 0)
    def template(outcome: String) =
      meter(tenant, task, "template", None, 0, 0, 0, outcome, redactions)
      Result(fallback, "template", None, outcome)

    if sys.env.get("LLM_DISABLED").contains("1") then return template("disabled")
    if usedThisMonth(tenant) >= p("monthly_token_budget").num.toLong then return template("blocked_budget")

    def tryLocal(why: String): Result =
      if !allowed("local") || localUrl.isEmpty then template(why)
      else if open("local") then template("breaker_open")
      else
        val t0 = System.currentTimeMillis()
        try
          val (text, in, out) = callLocal(system, clean, maxTokens)
          succeeded("local"); meter(tenant, task, "local", Some(localModel), in, out, System.currentTimeMillis() - t0, if why == "ok" then "ok" else "fallback", redactions)
          if text.isEmpty then template("empty") else Result(text, "local", Some(localModel), "ok")
        catch case e: Exception =>
          failed("local"); meter(tenant, task, "local", Some(localModel), 0, 0, System.currentTimeMillis() - t0, "error", redactions)
          template("error")

    provider match
      case "anthropic" if !allowed("anthropic") => meter(tenant, task, "anthropic", model, 0, 0, 0, "blocked_provider", redactions); tryLocal("blocked_provider")
      case "anthropic" if !hasAnthropic => tryLocal("no_credentials")
      case "anthropic" if open("anthropic") => meter(tenant, task, "anthropic", model, 0, 0, 0, "breaker_open", redactions); tryLocal("breaker_open")
      case "anthropic" =>
        val m = model.getOrElse(Config.llmModel)
        val t0 = System.currentTimeMillis()
        try
          val (text, in, out) = callAnthropic(m, system, clean, maxTokens)
          succeeded("anthropic"); meter(tenant, task, "anthropic", Some(m), in, out, System.currentTimeMillis() - t0, "ok", redactions)
          if text.isEmpty then tryLocal("empty") else Result(text, "anthropic", Some(m), "ok")
        catch
          case e @ (_: AnthropicServiceException | _: AnthropicIoException | _: RuntimeException) =>
            failed("anthropic"); meter(tenant, task, "anthropic", Some(m), 0, 0, System.currentTimeMillis() - t0, "error", redactions)
            println(s"  model call for $task fell back (${e.getClass.getSimpleName})")
            tryLocal("fallback")
      case _ => tryLocal("ok")

  def usage(tenant: String): ujson.Obj =
    Platform.migrate()
    val p = Policy.get(tenant)("model")
    val rows = Db.use(db => Db.rows(db,
      """SELECT task, provider, coalesce(model,''), count(*), sum(input_tokens), sum(output_tokens), count(*) FILTER (WHERE outcome <> 'ok'), round(avg(latency_ms))
         FROM model_calls WHERE tenant_id=? AND at >= date_trunc('month', now()) GROUP BY 1,2,3 ORDER BY 1,2""", tenant)(r =>
      ujson.Obj("task" -> r.getString(1), "provider" -> r.getString(2), "model" -> r.getString(3), "calls" -> r.getLong(4),
        "inputTokens" -> r.getLong(5), "outputTokens" -> r.getLong(6), "notOk" -> r.getLong(7), "avgLatencyMs" -> r.getLong(8))))
    ujson.Obj("budget" -> p("monthly_token_budget"), "used" -> usedThisMonth(tenant), "providersAllowed" -> p("providers_allowed"),
      "routes" -> p("routes"), "redact" -> p("redact"), "breakers" -> ujson.Obj.from(breakerState().map((k, v) => k -> ujson.Str(v))),
      "localConfigured" -> localUrl.isDefined, "anthropicConfigured" -> hasAnthropic, "byTask" -> ujson.Arr.from(rows))
