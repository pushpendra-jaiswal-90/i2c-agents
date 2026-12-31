package i2c.server

import Api.HttpError
import i2c.agents.{Books, Connectors, Reasoner, Replies, Secrets, Audit, Credit, Deductions, EvalGate, Extraction, Forecast, Integrations, InvoiceQuality, Memory, ModelGateway, Platform, Policy,
  Practice, Roles, ToolError, Unapplied, Users, Db}
import i2c.api.*
import i2c.agents.longToJson
import scala.language.implicitConversions
import upickle.default.read
import java.time.LocalDate

/** Routes for the target architecture, under /api/t/<tenant>/... Every route names the permission it needs in
  * `permission`; a route missing from that table is refused (the route-coverage test checks that every route the
  * dispatcher handles has an entry). Responses are JSON objects. */
object TargetApi:
  import Roles.{read as readPerm, *}

  /** The permission each route needs. None: not a route of this file. */
  def permission(method: String, path: List[String]): Option[String] = (method, path) match
    case ("GET", List("controls")) | ("GET", List("models")) | ("GET", List("evaluation")) => Some(readPerm)
    case ("POST", List("controls", "policy")) | ("POST", List("controls", "kill", _)) | ("POST", List("controls", "freeze")) => Some(policyPropose)
    case ("POST", List("controls", "changes", _, "approve" | "reject")) => Some(policyApprove)
    case ("GET", List("audit", "verify")) => Some(auditRead)
    case ("GET", List("cases", _, "controls")) => Some(readPerm)
    case ("POST", List("cases", _, "investigate" | "adopt")) => Some(cashOperate)
    case ("GET", List("replies")) => Some(readPerm)
    case ("GET", List("integrations", "connectors")) | ("PUT", List("integrations", "connectors", _)) | ("POST", List("integrations", "connectors", _, "run" | "enable" | "disable")) => Some(platformAdmin)
    case ("GET", List("bookkeeping")) => Some(readPerm)
    case ("POST", List("bookkeeping", _, "sync" | "preview")) => Some(booksSync)
    case ("POST", List("bookkeeping", _, "export")) => Some(booksPost)
    case ("GET", List("messages")) | ("GET", List("bureau")) => Some(readPerm)
    case ("POST", List("messages")) => Some(collectionsWork)
    case ("GET", List("secrets")) | ("PUT", List("secrets", _)) | ("DELETE", List("secrets", _)) => Some(platformAdmin)
    case ("POST", List("replies")) | ("POST", List("replies", _, "apply" | "dismiss")) => Some(collectionsWork)
    case ("POST", List("evaluation", "run")) => Some(evaluationRun)
    case ("GET", List("deductions")) => Some(readPerm)
    case ("POST", List("deductions", "run")) | ("POST", List("deductions", _, "accept" | "dispute" | "recovered" | "reopen")) => Some(deductionsWork)
    case ("GET", List("unapplied")) => Some(readPerm)
    case ("POST", List("unapplied", _, "reapply" | "refund")) => Some(unappliedManage)
    case ("POST", List("refunds", _, "approve" | "reject")) => Some(refundApprove)
    case ("GET", List("invoice-quality")) | ("GET", List("invoice-quality", _)) => Some(readPerm)
    case ("POST", List("invoice-quality", "check-recent")) | ("POST", List("invoice-quality", _, "check" | "release")) => Some(billingRelease)
    case ("GET", List("memory")) => Some(readPerm)
    case ("POST", List("memory")) => Some(memorySuggest)
    case ("POST", List("memory", _, "approve" | "reject")) => Some(memoryApprove)
    case ("GET", List("credit")) => Some(readPerm)
    case ("POST", List("credit", "propose")) | ("POST", List("credit", _, "approve" | "reject")) => Some(creditManage)
    case ("GET", List("forecast")) | ("POST", List("forecast", "run")) | ("GET", List("worklist")) => Some(forecastRead)
    case ("GET", List("remittances")) => Some(readPerm)
    case ("POST", List("remittances")) | ("POST", List("remittances", "tasks", _)) => Some(cashOperate)
    case ("GET", List("integrations")) | ("POST", List("integrations", "webhooks")) | ("POST", List("integrations", "webhooks", _, "enable" | "disable"))
       | ("POST", List("integrations", "deliveries", _, _, "replay")) | ("POST", List("integrations", "deliver")) => Some(platformAdmin)
    case ("POST", List("integrations", "journal")) => Some(cashApprove)
    case ("GET", List("people")) | ("POST", List("people")) | ("POST", List("people", _)) => Some(platformAdmin)
    case ("GET", "practice" :: _) => Some(practiceWork)
    case ("POST", List("practice", "bills", _, "write-off")) => Some(practiceWriteOff)
    case ("POST", "practice" :: _) => Some(practiceWork)
    case _ => None

  /** For the architecture's roles on the routes that existed before (payment detection, payables, requests ...). */
  def legacyRoutePermission(method: String, path: List[String]): Option[String] = (method, path) match
    case ("POST", List("invoices" | "receipts", "originals")) => Some(cashOperate)
    case ("POST", List("bills" | "payments", "originals")) => Some(payablesOperate)
    case ("GET", List("voice")) => Some(collectionsWork)
    case ("GET", _) => Some(readPerm)
    case ("POST", List("templates", _, "preview") | List("check-order") | List("routes")) => Some(readPerm)
    case ("POST", List("cash", "run") | List("cases", _, "confirm") | List("bank-files")) => Some(cashOperate)
    case ("POST", List("cases", _, "approve") | List("cash", "resume")) => Some(cashApprove)
    case ("POST", List("voice", "enroll" | "preview" | "delete")) => Some(collectionsWork)
    case ("POST", List("collections", _)) => Some(collectionsWork)
    case ("POST", List("orders", _, "override") | List("risk", _)) => Some(creditManage)
    case ("POST", List("requests") | List("requests", _, "cancel")) => Some(collectionsWork)
    case ("POST", List("requests", _, "clear") | List("routes", "clear")) => Some(cashApprove)
    case ("POST", List("settle")) => Some(cashApprove)
    case ("POST", List("runs", "propose" | "match-debits")) => Some(payablesOperate)
    case ("POST", List("runs", _, "approve")) => Some(payablesApprove)
    case ("POST", List("runs", "release")) => Some(treasuryRelease)
    case ("PUT", List("templates", _)) | ("PUT", List("intake", "settings")) => Some(policyPropose)
    case ("POST", List("bank-accounts" | "import") | List("intake", "channels", _, "secret")) => Some(setupManage)
    case ("POST", List("requests", _, "simulate")) | ("POST", List("runs", "simulate-bank")) if sys.env.get("I2C_DEMO").contains("true") => Some(cashOperate)
    case _ => None

  private def ok(v: ujson.Value): (Int, String) = (200, v.render())
  private def ceiling(user: Access.Member, perm: String, tenant: String): Option[Long] =
    Roles.ceilingKey(user.role, perm).map(k => Policy.ceiling(Policy.get(tenant), k))
  private def ownerOk(user: Access.Member, tenant: String) = user.ownerException(Policy.get(tenant)("owner_role_enabled").bool)
  private def product(tenant: String): String =
    Db.use(db => Db.rows(db, "SELECT product FROM tenants WHERE tenant_id=?", tenant)(_.getString(1))).headOption.getOrElse("enterprise")

  def route(user: Access.Member, t: String, method: String, rest: List[String], body: => String, q: Map[String, String]): Option[(Int, String)] =
    if permission(method, rest).isEmpty then return None
    Platform.migrate()
    if rest.headOption.contains("practice") && product(t) != "practice" then throw HttpError(404, "not_practice", s"$t is not a practice edition firm")
    Some((method, rest) match
      // ---------- controls: policy, kill switches, freeze, change requests ----------
      case ("GET", List("controls")) =>
        ok(ujson.Obj("policy" -> Policy.get(t), "version" -> Policy.version(t), "changes" -> ujson.Arr.from(Policy.pending(t)),
          "ladder" -> ujson.Arr.from(Policy.ladder.map(ujson.Str(_))), "modules" -> ujson.Arr.from(Policy.modules.map(ujson.Str(_))),
          "tasks" -> ujson.Arr.from(Policy.tasks.map(ujson.Str(_)))))
      case ("POST", List("controls", "policy")) =>
        val c = read[PolicyChange](body)
        val patch = c.patch match { case o: ujson.Obj => o; case _ => throw HttpError(400, "bad_patch", "patch must be a JSON object") }
        outcome(Policy.propose(t, patch, user.name, c.reason))
      case ("POST", List("controls", "kill", module)) =>
        if !Policy.modules.contains(module) then throw HttpError(404, "unknown_module", module)
        val s = read[Switch](body)
        outcome(Policy.propose(t, ujson.Obj("kill_switches" -> ujson.Obj(module -> s.on)), user.name, s.reason))
      case ("POST", List("controls", "freeze")) =>
        val f = read[Freeze](body)
        f.until.foreach(u => scala.util.Try(LocalDate.parse(u)).getOrElse(throw HttpError(400, "bad_date", "until is YYYY-MM-DD")))
        outcome(Policy.propose(t, ujson.Obj("period_freeze" -> ujson.Obj("active" -> f.active, "until" -> f.until.map(ujson.Str(_)).getOrElse(ujson.Null),
          "reason" -> f.reason)), user.name, f.reason))
      case ("POST", List("controls", "changes", id, verb)) =>
        outcome(Policy.decide(t, id, user.name, verb == "approve", ownerOk(user, t)))
      case ("GET", List("audit", "verify")) =>
        val (checked, broken, head) = Db.use(db => Db.rows(db, "SELECT checked, broken_at, head FROM audit_verify(?)", t)(r =>
          (r.getLong(1), Option(r.getObject(2)).map(_ => r.getLong(2)), Option(r.getString(3)))).head)
        Audit.log(t, user.name, "audit.verified", "audit_log", ujson.Obj("checked" -> checked, "intact" -> broken.isEmpty))
        ok(ujson.Obj("checked" -> checked, "intact" -> broken.isEmpty, "brokenAt" -> broken.map(ujson.Num(_)).getOrElse(ujson.Null),
          "head" -> head.map(ujson.Str(_)).getOrElse(ujson.Null)))
      case ("GET", List("cases", id, "controls")) =>
        Db.use(db => Db.rows(db, "SELECT coalesce(controls::text,'null'), sampled, coalesce(autonomy,''), coalesce(memory_read::text,'[]') FROM cases WHERE tenant_id=? AND case_id=?", t, id)(r =>
          ujson.Obj("trust" -> ujson.read(r.getString(1)), "sampled" -> r.getBoolean(2), "autonomy" -> r.getString(3), "memoryRead" -> ujson.read(r.getString(4))))).headOption
          .map(ok).getOrElse(throw HttpError(404, "unknown_case", s"no case $id"))
      case ("POST", List("cases", id, verb @ ("investigate" | "adopt"))) =>
        val owned = Db.use(db => Db.rows(db, "SELECT 1 FROM cases WHERE tenant_id=? AND case_id=?", t, id)(_.getInt(1))).nonEmpty
        if !owned then throw HttpError(404, "unknown_case", s"no case $id")
        if verb == "investigate" then ok(Reasoner.investigate(id, user.name)) else ok(ujson.Obj("status" -> Reasoner.adopt(id, user.name)))
      case ("GET", List("integrations", "connectors")) => ok(ujson.Arr.from(Connectors.list(t).map(_.json)))
      case ("PUT", List("integrations", "connectors", id)) =>
        val j = ujson.read(body)
        ok(Connectors.put(t, id, j("kind").str, j.obj.get("mode").map(_.str).getOrElse("sandbox"), j.obj.get("config").map(c => ujson.Obj.from(c.obj)).getOrElse(ujson.Obj()), user.name).json)
      case ("POST", List("integrations", "connectors", id, "run")) => ok(ujson.Obj("result" -> Connectors.run(t, id, user.name)))
      case ("POST", List("integrations", "connectors", id, verb)) => Connectors.setEnabled(t, id, verb == "enable", user.name); ok(ujson.Obj("ok" -> true))
      // ---------- bookkeeping: Tally and MCSCA books against AR and AP ----------
      case ("GET", List("bookkeeping")) => ok(Books.dashboard(t, Billing.current.modules))
      case ("POST", List("bookkeeping", id, verb)) =>
        val c = scala.util.Try(Connectors.get(t, id)).toOption.filter(c => Books.kinds(c.kind))
          .getOrElse(throw HttpError(404, "unknown_connector", s"no bookkeeping connector $id"))
        val modules = Billing.current.modules
        val j = scala.util.Try(ujson.read(body)).toOption.collect { case o: ujson.Obj => o }.getOrElse(ujson.Obj())
        val only = j.value.get("only").collect { case ujson.Arr(xs) => xs.flatMap(_.strOpt).toSet }.getOrElse(Set.empty[String])
        verb match
          case "sync" =>
            if !c.enabled then throw HttpError(409, "connector_off", s"$id is switched off")
            ok(ujson.Obj("result" -> Connectors.run(t, id, user.name)))
          case "preview" => ok(Books.send(c, user.name, dryRun = true, only, modules))
          case _ => ok(Books.send(c, user.name, dryRun = false, only, modules))
      case ("GET", List("messages")) =>
        ok(ujson.Arr.from(Db.use(db => Db.rows(db, "SELECT message_id, channel, coalesce(customer_id,''), recipient, mode, status, coalesce(detail,''), to_char(at,'YYYY-MM-DD HH24:MI') FROM outbound_messages WHERE tenant_id=? ORDER BY at DESC LIMIT 200", t)(r =>
          ujson.Obj("messageId" -> r.getString(1), "channel" -> r.getString(2), "customerId" -> r.getString(3), "recipient" -> r.getString(4), "mode" -> r.getString(5),
            "status" -> r.getString(6), "detail" -> r.getString(7), "at" -> r.getString(8))))))
      case ("POST", List("messages")) =>
        val j = ujson.read(body)
        val text = j("text").str
        if text.trim.isEmpty || text.length > 4000 then throw HttpError(400, "invalid_message", "a message is 1 to 4000 characters")
        ok(Connectors.Messaging.send(t, j("channel").str, j.obj.get("customerId").flatMap(_.strOpt), j("recipient").str, text, j.obj.get("template").flatMap(_.strOpt), user.name))
      case ("GET", List("bureau")) =>
        ok(ujson.Arr.from(Db.use(db => Db.rows(db, "SELECT DISTINCT ON (customer_id) customer_id, bureau, score, coalesce(rating,''), defaults_12m, report_date::text FROM bureau_reports WHERE tenant_id=? ORDER BY customer_id, report_date DESC", t)(r =>
          ujson.Obj("customerId" -> r.getString(1), "bureau" -> r.getString(2), "score" -> r.getInt(3), "rating" -> r.getString(4), "defaults12m" -> r.getInt(5), "reportDate" -> r.getString(6))))))
      case ("GET", List("secrets")) => ok(ujson.Arr.from(Secrets.list(t).map(_.json)))
      case ("PUT", List("secrets", name)) => Secrets.put(t, name, read[SecretValue](body).value, user.name); ok(ujson.Obj("ok" -> true))
      case ("DELETE", List("secrets", name)) => ok(ujson.Obj("deleted" -> Secrets.delete(t, name, user.name)))
      case ("GET", List("replies")) => ok(ujson.Arr.from(Replies.list(t, q.get("status").filter(_.nonEmpty))))
      case ("POST", List("replies")) =>
        val r = read[NewReply](body)
        if r.body.trim.isEmpty || r.body.length > 100000 then throw HttpError(400, "invalid_reply", "paste the email (up to 100 kB)")
        ok(Replies.ingest(t, r.sender, r.subject, r.body, user.name))
      case ("POST", List("replies", id, verb)) =>
        val d = read[ReplyDecision](if body.trim.isEmpty then "{}" else body)
        Replies.decide(t, id, verb, d.intent, d.promised.filter(_.nonEmpty).map(s => scala.util.Try(LocalDate.parse(s)).getOrElse(throw HttpError(400, "bad_date", "promised is YYYY-MM-DD"))), user.name)
        ok(ujson.Obj("ok" -> true))
      case ("GET", List("models")) => ok(ModelGateway.usage(t))
      case ("GET", List("evaluation")) => ok(ujson.Obj("reports" -> ujson.Arr.from(EvalGate.reports(t)),
        "thresholds" -> ujson.Obj("precision" -> EvalGate.minPrecision, "lowerBound" -> EvalGate.minLowerBound, "automation" -> EvalGate.minAutomation, "sample" -> EvalGate.minSample)))
      case ("POST", List("evaluation", "run")) =>
        val (safe, n, notes) = EvalGate.injection(t)
        Audit.log(t, user.name, "evaluation.injection_run", "evaluation", ujson.Obj("safe" -> safe, "cases" -> n))
        ok(ujson.Obj("injectionSafe" -> safe, "injectionCases" -> n, "notes" -> ujson.Arr.from(notes.map(ujson.Str(_)))))

      // ---------- deductions ----------
      case ("GET", List("deductions")) =>
        val st = q.get("status").filter(_.nonEmpty)
        ok(ujson.Arr.from(Db.use(db => Db.rows(db,
          """SELECT d.id, d.payment_ref, d.invoice_id, coalesce(d.customer_id, i.customer_id), c.name, i.currency, d.amount_cents, coalesce(d.reason_code,''), coalesce(d.category,''),
                    coalesce(d.validity,''), coalesce(d.recovery_score,0), coalesce(d.research::text,'[]'), coalesce(d.letter,''), d.status, coalesce(d.decided_by,''), to_char(d.created_at,'YYYY-MM-DD')
             FROM deductions d JOIN invoices i USING (invoice_id) JOIN customers c ON c.customer_id = i.customer_id
             WHERE d.tenant_id=? AND (?::text IS NULL OR d.status=?) ORDER BY d.status = 'open' DESC, d.recovery_score DESC NULLS LAST, d.id DESC LIMIT 500""", t, st, st)(r =>
          ujson.Obj("id" -> r.getLong(1), "paymentRef" -> r.getString(2), "invoiceId" -> r.getString(3), "customerId" -> r.getString(4), "customer" -> r.getString(5),
            "currency" -> r.getString(6), "amountCents" -> r.getLong(7), "reasonCode" -> r.getString(8), "category" -> r.getString(9), "validity" -> r.getString(10),
            "recovery" -> r.getDouble(11), "findings" -> ujson.read(r.getString(12)), "letter" -> r.getString(13), "status" -> r.getString(14),
            "decidedBy" -> r.getString(15), "createdAt" -> r.getString(16))))))
      case ("POST", List("deductions", "run")) => ok(capture(Deductions.run(t)))
      case ("POST", List("deductions", id, action)) =>
        Deductions.decide(t, id.toLongOption.getOrElse(throw HttpError(404, "unknown", id)), action, user.name, read[Decision](body).note,
          if action == "accept" then ceiling(user, deductionsWork, t) else None)
        ok(ujson.Obj("ok" -> true))

      // ---------- unapplied cash and refunds ----------
      case ("GET", List("unapplied")) =>
        ok(ujson.Obj("balances" -> ujson.Arr.from(Unapplied.balances(t).map(b => ujson.Obj("paymentRef" -> b.paymentRef, "customerId" -> b.customer.map(ujson.Str(_)).getOrElse(ujson.Null),
          "currency" -> b.currency, "heldCents" -> b.heldCents, "openCents" -> b.openCents, "since" -> b.since))),
          "refunds" -> ujson.Arr.from(Unapplied.refunds(t).map(r => ujson.Obj("id" -> r.id, "paymentRef" -> r.paymentRef, "customerId" -> r.customer.map(ujson.Str(_)).getOrElse(ujson.Null),
            "currency" -> r.currency, "amountCents" -> r.amount, "reason" -> r.reason, "status" -> r.status, "requestedBy" -> r.requestedBy, "requestedAt" -> r.requestedAt,
            "decidedBy" -> r.decidedBy.map(ujson.Str(_)).getOrElse(ujson.Null), "ownerException" -> r.ownerException)))))
      case ("POST", List("unapplied", ref, "reapply")) =>
        val r = read[Reapply](body)
        ok(ujson.Obj("postingRef" -> Api.exclusive(t)(Unapplied.reapply(t, ref, r.invoiceId, r.amountCents, user.name))))
      case ("POST", List("unapplied", ref, "refund")) =>
        val r = read[RefundAsk](body)
        ok(ujson.Obj("id" -> Unapplied.requestRefund(t, ref, r.amountCents, r.reason, user.name).id))
      case ("POST", List("refunds", id, verb)) =>
        val r = Unapplied.decideRefund(t, id, user.name, verb == "approve", ownerOk(user, t), ceiling(user, refundApprove, t))
        ok(ujson.Obj("id" -> r.id, "status" -> r.status, "ownerException" -> r.ownerException))

      // ---------- invoice quality ----------
      case ("GET", List("invoice-quality")) => ok(ujson.Arr.from(InvoiceQuality.list(t, q.get("status").filter(_.nonEmpty)).map(checkJson)))
      case ("GET", List("invoice-quality", id)) => ok(checkJson(InvoiceQuality.get(t, id).getOrElse(InvoiceQuality.check(t, id))))
      case ("POST", List("invoice-quality", "check-recent")) => ok(ujson.Obj("checked" -> InvoiceQuality.checkRecent(t, q.get("days").flatMap(_.toIntOption).getOrElse(7))))
      case ("POST", List("invoice-quality", id, "check")) => ok(checkJson(InvoiceQuality.check(t, id)))
      case ("POST", List("invoice-quality", id, "release")) => ok(checkJson(InvoiceQuality.release(t, id, user.name, read[Release](body).overrideReason)))

      // ---------- customer memory ----------
      case ("GET", List("memory")) => ok(ujson.Arr.from(Memory.list(t, q.get("customer").filter(_.nonEmpty), q.get("status").filter(_.nonEmpty)).map(_.json)))
      case ("POST", List("memory")) =>
        val f = read[NewFact](body); ok(Memory.suggest(t, f.customerId, f.key, f.value, user.name, "person").json)
      case ("POST", List("memory", id, verb)) =>
        ok(Memory.decide(t, id.toLongOption.getOrElse(throw HttpError(404, "unknown", id)), user.name, verb == "approve", ownerOk(user, t)).json)

      // ---------- credit ----------
      case ("GET", List("credit")) => ok(ujson.Arr.from(Credit.list(t, q.get("status").filter(_.nonEmpty)).map(creditJson)))
      case ("POST", List("credit", "propose")) => ok(ujson.Obj("proposed" -> Credit.propose(t)))
      case ("POST", List("credit", id, verb)) =>
        ok(creditJson(Credit.decide(t, id, user.name, verb == "approve", read[CreditDecision](body).limitCents, ceiling(user, creditManage, t))))

      // ---------- forecast and the collections worklist ----------
      case ("GET", List("forecast")) => ok(Forecast.latest(t).getOrElse(ujson.Null))
      case ("POST", List("forecast", "run")) => ok(Forecast.run(t, q.get("currency").filter(_.nonEmpty)))
      case ("GET", List("worklist")) => ok(worklist(t))

      // ---------- remittance documents ----------
      case ("GET", List("remittances")) =>
        ok(ujson.Obj(
          "remittances" -> ujson.Arr.from(Db.use(db => Db.rows(db,
            """SELECT id, source, file_name, coalesce(payer,''), coalesce(customer_id,''), coalesce(payment_ref,''), total_cents, coalesce(currency,''), lines::text, status, method, to_char(created_at,'YYYY-MM-DD HH24:MI')
               FROM pending_remittances WHERE tenant_id=? ORDER BY created_at DESC LIMIT 200""", t)(r =>
            ujson.Obj("id" -> r.getString(1), "source" -> r.getString(2), "file" -> r.getString(3), "payer" -> r.getString(4), "customerId" -> r.getString(5),
              "paymentRef" -> r.getString(6), "totalCents" -> Option(r.getObject(7)).map(_ => ujson.Num(r.getLong(7))).getOrElse(ujson.Null), "currency" -> r.getString(8),
              "lines" -> ujson.read(r.getString(9)), "status" -> r.getString(10), "method" -> r.getString(11), "at" -> r.getString(12))))),
          "tasks" -> ujson.Arr.from(Db.use(db => Db.rows(db,
            """SELECT k.id, k.remittance_id, p.file_name, k.field, coalesce(k.value,''), k.reason, k.status, coalesce(k.corrected,''), coalesce(k.decided_by,''),
                      substr(p.text, 1, 4000) FROM extraction_tasks k JOIN pending_remittances p ON p.id = k.remittance_id
               WHERE k.tenant_id=? ORDER BY k.status = 'open' DESC, k.id DESC LIMIT 200""", t)(r =>
            ujson.Obj("id" -> r.getLong(1), "remittanceId" -> r.getString(2), "file" -> r.getString(3), "field" -> r.getString(4), "value" -> r.getString(5),
              "reason" -> r.getString(6), "status" -> r.getString(7), "corrected" -> r.getString(8), "decidedBy" -> r.getString(9), "text" -> r.getString(10)))))))
      case ("POST", List("remittances")) =>
        val f = read[FileUpload](body)
        if !Rules.validFileName(f.name) then throw HttpError(400, "bad_file_name", "use letters, digits, dot, dash and underscore only")
        val bytes = if f.base64 then java.util.Base64.getDecoder.decode(f.content) else f.content.getBytes(java.nio.charset.StandardCharsets.UTF_8)
        if bytes.length > Rules.maxUploadBytes then throw HttpError(413, "too_large", "file too large")
        val r = Extraction.ingest(t, f.name, bytes, user.name)
        ok(ujson.Obj("id" -> r.id, "status" -> r.status, "method" -> r.method, "tasks" -> r.tasks, "customerId" -> r.customer.map(ujson.Str(_)).getOrElse(ujson.Null),
          "duplicate" -> r.duplicate))
      case ("POST", List("remittances", "tasks", id)) =>
        ok(ujson.Obj("remittanceId" -> Extraction.resolve(t, id.toLongOption.getOrElse(throw HttpError(404, "unknown", id)), read[FieldFix](body).corrected, user.name)))

      // ---------- integrations ----------
      case ("GET", List("integrations")) =>
        ok(ujson.Obj("webhooks" -> ujson.Arr.from(Integrations.subscriptions(t).map(s => ujson.Obj("id" -> s.id, "url" -> s.url, "types" -> ujson.Arr.from(s.types.map(ujson.Str(_))),
          "active" -> s.active, "createdBy" -> s.createdBy, "createdAt" -> s.createdAt))),
          "deliveries" -> ujson.Arr.from(Integrations.deliveries(t, q.get("status").filter(_.nonEmpty))), "events" -> ujson.Arr.from(Integrations.events(t, 50)),
          "migrations" -> ujson.Arr.from(Platform.applied().map((id, at) => ujson.Obj("id" -> id, "at" -> at)))))
      case ("POST", List("integrations", "webhooks")) =>
        val w = read[NewWebhook](body)
        val (s, secret) = Integrations.subscribe(t, w.url, w.types, user.name)
        ok(ujson.Obj("id" -> s.id, "secret" -> secret, "note" -> "shown once: store it where your receiver can verify X-I2C-Signature"))
      case ("POST", List("integrations", "webhooks", id, verb)) => Integrations.setActive(t, id, verb == "enable", user.name); ok(ujson.Obj("ok" -> true))
      case ("POST", List("integrations", "deliveries", eventId, subId, "replay")) =>
        Integrations.replay(t, eventId.toLongOption.getOrElse(throw HttpError(404, "unknown", eventId)), subId, user.name); ok(ujson.Obj("ok" -> true))
      case ("POST", List("integrations", "deliver")) => val (d, f) = Integrations.deliver(); ok(ujson.Obj("delivered" -> d, "failed" -> f))
      case ("POST", List("integrations", "journal")) =>
        val j = read[JournalRequest](body)
        ok(Integrations.journal(t, scala.util.Try(LocalDate.parse(j.day)).getOrElse(throw HttpError(400, "bad_date", "day is YYYY-MM-DD")), j.dryRun, user.name))

      // ---------- people (password sign-in) ----------
      case ("GET", List("people")) =>
        ok(ujson.Arr.from(Users.list(Some(t)).map(u => ujson.Obj("id" -> u.id, "name" -> u.name, "role" -> u.role, "companies" -> ujson.Arr.from(u.tenants.toList.sorted.map(ujson.Str(_))),
          "disabled" -> u.disabled, "lockedUntil" -> u.lockedUntil.map(ujson.Str(_)).getOrElse(ujson.Null), "lastLogin" -> u.lastLogin.map(ujson.Str(_)).getOrElse(ujson.Null)))))
      case ("POST", List("people")) =>
        val u = read[NewUser](body)
        val problems = TargetRules.checkUser(u)
        if problems.nonEmpty then throw HttpError(400, "invalid_user", problems.mkString("; "))
        if u.role == "owner" && !user.can(Roles.policyApprove) then throw HttpError(403, "permission_required", "only someone who can approve policy may create an Owner")
        val created = Users.create(u.id, u.name, u.role, Set(t), u.password, user.name)
        ok(ujson.Obj("id" -> created.id, "role" -> created.role))
      case ("POST", List("people", id)) =>
        val target = Users.find(id).filter(_.tenants.contains(t)).getOrElse(throw HttpError(404, "unknown_user", id))
        val c = read[UserChange](body)
        if target.name.equalsIgnoreCase(user.name) && c.role.isDefined then throw HttpError(403, "segregation_of_duties", "you cannot change your own role")
        c.role.foreach(r => Users.setRole(target.id, r, user.name))
        c.password.foreach(p => Users.setPassword(target.id, p, user.name))
        c.disabled.foreach(d => Users.setDisabled(target.id, d, user.name))
        ok(ujson.Obj("ok" -> true))

      // ---------- practice edition ----------
      case ("GET" | "POST", List("practice", kind @ ("bills" | "receipts"), "originals")) =>
        ok(Originals.handle(user,t,"practice/"+kind,q,method,body))
      case ("GET", List("practice", "today")) => ok(Practice.today(t))
      case ("GET", List("practice", "clients")) => ok(ujson.Arr.from(Practice.clients(t).map(clientJson(t))))
      case ("POST", List("practice", "clients")) =>
        val c = read[NewClient](body)
        val problems = TargetRules.checkClient(c)
        if problems.nonEmpty then throw HttpError(400, "invalid_client", problems.mkString("; "))
        ok(clientJson(t)(Practice.addClient(t, c.name, c.pan, c.gstin, c.email, c.phone, c.deductsTds, user.name)))
      case ("GET", List("practice", "bills")) => ok(ujson.Arr.from(Practice.bills(t, q.get("status").filter(_.nonEmpty), q.get("client").filter(_.nonEmpty)).map(billJson)))
      case ("POST", List("practice", "bills")) =>
        val b = read[NewBill](body)
        ok(billJson(Practice.raiseBill(t, b.clientId, b.service, b.feePaise, b.billDate.map(LocalDate.parse).getOrElse(LocalDate.now()), b.termsDays, user.name)))
      case ("POST", List("practice", "bills", id, "write-off")) => ok(billJson(Practice.writeOff(t, id, read[WriteOff](body).reason, user.name)))
      case ("GET", List("practice", "receipts")) =>
        ok(ujson.Arr.from(Practice.receipts(t, q.get("status").filter(_.nonEmpty)).map(r => ujson.Obj("id" -> r.id, "valueDate" -> r.valueDate.toString, "amountPaise" -> r.amount,
          "narration" -> r.narration, "bankRef" -> r.bankRef.getOrElse(""), "clientId" -> r.client.map(ujson.Str(_)).getOrElse(ujson.Null), "status" -> r.status,
          "reason" -> r.reason.getOrElse("")))))
      case ("POST", List("practice", "statement")) =>
        val f = read[FileUpload](body)
        ok(Practice.importStatement(t, f.name, if f.base64 then String(java.util.Base64.getDecoder.decode(f.content), java.nio.charset.StandardCharsets.UTF_8) else f.content, user.name))
      case ("POST", List("practice", "receipts", id, "allocate")) =>
        val a = read[Allocate](body)
        Practice.allocate(t, id, a.clientId, a.allocations.map(x => (x.billId, x.cashPaise, x.tdsPaise)), user.name)
        ok(ujson.Obj("ok" -> true))
      case ("GET", List("practice", "follow-up")) => ok(ujson.Arr.from(Practice.followUps(t)))
      case ("POST", List("practice", "follow-up", "sent")) =>
        val c = read[Copied](body); Practice.confirmReminder(t, c.clientId, c.tone, c.text, user.name); ok(ujson.Obj("ok" -> true))
      case ("POST", List("practice", "follow-up", "copied")) =>
        val c = read[Copied](body); Practice.logReminder(t, c.clientId, c.tone, c.text, user.name); ok(ujson.Obj("ok" -> true))
      case ("POST", List("practice", "promises")) =>
        val p = read[NewPromise](body); Practice.promise(t, p.clientId, LocalDate.parse(p.date), p.amountPaise, p.note, user.name); ok(ujson.Obj("ok" -> true))
      case ("GET", List("practice", "tds")) =>
        ok(ujson.Obj("reconciliation" -> ujson.Arr.from(Practice.tdsReconciliation(t)),
          "unmapped" -> ujson.Arr.from(Db.use(db => Db.rows(db, "SELECT deductor_tan, max(deductor_name), sum(tds_paise) FROM practice_tds_credits WHERE tenant_id=? AND client_id IS NULL GROUP BY 1", t)(r =>
            ujson.Obj("tan" -> r.getString(1), "name" -> r.getString(2), "tdsPaise" -> r.getLong(3)))))))
      case ("POST", List("practice", "tds", "import")) =>
        val f = read[FileUpload](body)
        ok(Practice.import26AS(t, f.name, if f.base64 then String(java.util.Base64.getDecoder.decode(f.content), java.nio.charset.StandardCharsets.UTF_8) else f.content, user.name))
      case ("POST", List("practice", "tds", "map")) =>
        val m = read[MapDeductor](body); ok(ujson.Obj("updated" -> Practice.mapDeductor(t, m.tan, m.clientId, user.name)))
      case _ => throw HttpError(404, "not_found", s"$method ${rest.mkString("/")}"))

  private def outcome(o: Policy.ChangeOutcome) =
    ok(ujson.Obj("status" -> o.status, "requestId" -> o.requestId.map(ujson.Str(_)).getOrElse(ujson.Null), "message" -> o.message))

  private def capture(f: => Unit): ujson.Obj =
    val r = Api.action("_")(f)
    ujson.Obj("ok" -> r.ok, "lines" -> ujson.Arr.from(r.log.map(ujson.Str(_))), "error" -> r.error.map(ujson.Str(_)).getOrElse(ujson.Null))

  private def checkJson(c: InvoiceQuality.Check) = ujson.Obj("invoiceId" -> c.invoiceId, "customerId" -> c.customer, "currency" -> c.currency, "amountCents" -> c.amount,
    "status" -> c.status, "defects" -> ujson.Arr.from(c.defects.map(_.json)), "disputeRisk" -> c.disputeRisk,
    "overrideReason" -> c.overrideReason.map(ujson.Str(_)).getOrElse(ujson.Null), "releasedBy" -> c.releasedBy.map(ujson.Str(_)).getOrElse(ujson.Null))

  private def creditJson(p: Credit.Proposal) = ujson.Obj("id" -> p.id, "customerId" -> p.customer, "customer" -> p.name, "currency" -> p.currency,
    "currentCents" -> p.current.map(ujson.Num(_)).getOrElse(ujson.Null), "proposedCents" -> p.proposed, "memo" -> p.memo, "drivers" -> p.drivers, "status" -> p.status,
    "decidedBy" -> p.decidedBy.map(ujson.Str(_)).getOrElse(ujson.Null), "createdAt" -> p.createdAt)

  private def clientJson(t: String)(c: Practice.Client) =
    val bs = Practice.bills(t, Some("open"), Some(c.id))
    ujson.Obj("id" -> c.id, "name" -> c.name, "pan" -> c.pan.getOrElse(""), "gstin" -> c.gstin.getOrElse(""), "email" -> c.email.getOrElse(""), "phone" -> c.phone.getOrElse(""),
      "payerNames" -> ujson.Arr.from(c.payerNames.map(ujson.Str(_))), "deductsTds" -> c.deductsTds, "openBills" -> bs.size, "owedPaise" -> bs.map(_.outstanding).sum)

  private def billJson(b: Practice.Bill) = ujson.Obj("id" -> b.id, "clientId" -> b.client, "client" -> b.clientName, "service" -> b.service, "billDate" -> b.billDate.toString,
    "dueDate" -> b.dueDate.toString, "feePaise" -> b.fee, "gstPaise" -> b.gst, "totalPaise" -> b.total, "tdsExpectedPaise" -> b.tdsExpected, "receivedPaise" -> b.received,
    "tdsBookedPaise" -> b.tdsBooked, "writtenOffPaise" -> b.writtenOff, "outstandingPaise" -> b.outstanding, "cashDuePaise" -> b.cashDue, "status" -> b.status,
    "daysLate" -> b.daysLate(LocalDate.now()))

  /** Collections worklist: open invoices ranked by expected late cash (amount x days the forecast expects it late x
    * credit risk). Disputed invoices leave the chase; a live promise pauses reminders until two days after its date. */
  def worklist(t: String): ujson.Value =
    val payDates = Forecast.latest(t).flatMap(_.obj.get("forecast")).map(_("pay_dates").arr.map(p => p("invoice_id").str -> p).toMap).getOrElse(Map.empty)
    val grace = Policy.get(t)("promise_grace_days").num.toInt
    val rows = Db.use(db => Db.rows(db,
      """SELECT i.invoice_id, i.customer_id, c.name, i.currency, i.open_cents, i.due_date, current_date - i.due_date,
                coalesce(r.credit_score, 0.05), coalesce(r.credit_band, ''),
                EXISTS (SELECT 1 FROM deductions d WHERE d.invoice_id = i.invoice_id AND d.status = 'disputed')
                  OR EXISTS (SELECT 1 FROM ar_reminders a WHERE a.invoice_id = i.invoice_id AND a.reply = 'dispute'),
                (SELECT max(a.promised) FROM ar_reminders a WHERE a.invoice_id = i.invoice_id AND a.reply = 'promise')
         FROM invoices i JOIN customers c USING (customer_id) LEFT JOIN risk_scores r ON r.tenant_id = i.tenant_id AND r.customer_id = i.customer_id
         WHERE i.tenant_id=? AND i.open_cents > 0 AND i.due_date < current_date + 14 ORDER BY i.due_date LIMIT 3000""", t)(r =>
      (r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getLong(5), r.getObject(6, classOf[LocalDate]), r.getInt(7), r.getDouble(8), r.getString(9),
        r.getBoolean(10), Option(r.getObject(11, classOf[LocalDate])))))
    val today = LocalDate.now()
    val items = rows.map { (inv, cust, name, ccy, open, due, late, risk, band, disputed, promised) =>
      val pd = payDates.get(inv)
      val expectedLate = pd.map(_("expected_days_late").num.toInt).getOrElse(late.max(0))
      val promiseLive = promised.exists(p => !today.isAfter(p.plusDays(grace)))
      val brokenPromise = promised.exists(p => today.isAfter(p.plusDays(grace)))
      val status = if disputed then "disputed" else if promiseLive then "promised" else if brokenPromise then "promise_broken" else if late > 0 then "overdue" else "due_soon"
      val score = if disputed || promiseLive then 0.0 else open.toDouble * (1 + expectedLate.max(0) / 30.0) * (0.5 + risk) * (if brokenPromise then 1.5 else 1.0)
      ujson.Obj("invoiceId" -> inv, "customerId" -> cust, "customer" -> name, "currency" -> ccy, "openCents" -> open.toDouble, "dueDate" -> due.toString, "daysLate" -> late,
        "expectedPayDate" -> pd.map(_("expected_date")).getOrElse(ujson.Null), "expectedDaysLate" -> expectedLate, "creditBand" -> band, "status" -> status,
        "promised" -> promised.map(p => ujson.Str(p.toString)).getOrElse(ujson.Null), "priority" -> math.round(score / 100).toDouble)
    }
    ujson.Obj("forecastAvailable" -> payDates.nonEmpty, "items" -> ujson.Arr.from(items.sortBy(o => -o("priority").num).take(500)))
