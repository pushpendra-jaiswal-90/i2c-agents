package i2c.web

import i2c.api.*
import org.scalajs.dom
import scala.concurrent.{ExecutionContext, Future}
import scala.scalajs.concurrent.JSExecutionContext
import scala.scalajs.js
import scala.scalajs.js.JSConverters.*
import scala.scalajs.js.annotation.{JSExport, JSExportTopLevel}
import upickle.default.{ReadWriter, read, write}

/** The browser's binding to the I2C API, written in Scala and compiled to an ES module by Scala.js.
  *
  * Requests and responses are the same case classes the JVM API serves (`i2c.api`), so the JSON contract is checked by
  * the compiler on both sides. React gets plain JavaScript objects (camelCase fields, money in minor units) and plain
  * Promises; a failed call rejects with an Error whose `code` is the API's error code. */
@JSExportTopLevel("I2C")
object Client:
  private given ExecutionContext = JSExecutionContext.queue

  // Same origin by default: Next.js forwards /api/... to the Scala API.
  private var base = "/api"

  @JSExport def setBaseUrl(url: String): Unit = base = url.stripSuffix("/")

  // Admin token, sent only on /admin calls; the console keeps it in sessionStorage, never in a cookie or the URL.
  private var adminToken = ""
  @JSExport def setAdminToken(t: String): Unit = adminToken = Option(t).map(_.trim).getOrElse("")

  // ---------- transport ----------
  private def toJs[T: ReadWriter](v: T): js.Any = js.JSON.parse(write(v))

  private def call[Req: ReadWriter, Res: ReadWriter](method: String, path: String, body: Option[Req]): js.Promise[js.Any] =
    val init = new dom.RequestInit {}
    init.method = method.asInstanceOf[dom.HttpMethod]
    val headers = js.Dictionary("Accept" -> "application/json", "Content-Type" -> "application/json")
    if (path.startsWith("/admin/") || path.contains("/intake/channels/")) && adminToken.nonEmpty then headers("X-Admin-Token") = adminToken
    init.headers = headers
    body.foreach(b => init.body = write(b))
    val f: Future[js.Any] =
      for
        resp <- dom.fetch(s"$base$path", init).toFuture
        text <- resp.text().toFuture
      yield
        if resp.ok then toJs(read[Res](text))
        else
          val err = scala.util.Try(read[ApiError](text)).getOrElse(ApiError(s"http_${resp.status}", text.take(300)))
          val e = js.Error(err.message)
          e.asInstanceOf[js.Dynamic].code = err.error
          e.asInstanceOf[js.Dynamic].status = resp.status
          throw js.JavaScriptException(e)
    f.toJSPromise

  private def get[Res: ReadWriter](path: String) = call[Unit, Res]("GET", path, None)
  private def post[Req: ReadWriter, Res: ReadWriter](path: String, body: Req) = call[Req, Res]("POST", path, Some(body))
  private def enc(s: String) = js.URIUtils.encodeURIComponent(s)
  private def t(tenant: String) = s"/t/${enc(tenant)}"

  // ---------- reads ----------
  @JSExport def tenants(): js.Promise[js.Any] = get[List[Tenant]]("/tenants")
  @JSExport def summary(tenant: String): js.Promise[js.Any] = get[Summary](s"${t(tenant)}/summary")
  @JSExport def cases(tenant: String): js.Promise[js.Any] = get[List[CaseRow]](s"${t(tenant)}/cases")
  @JSExport def caseDetail(tenant: String, caseId: String): js.Promise[js.Any] = get[CaseDetail](s"${t(tenant)}/cases/${enc(caseId)}")
  @JSExport def invoices(tenant: String, query: js.UndefOr[js.Dictionary[js.Any]] = js.undefined): js.Promise[js.Any] =
    get[List[InvoiceRow]](s"${t(tenant)}/invoices${qs(query)}")
  @JSExport def market(tenant: String) = get[List[MarketListing]](s"${t(tenant)}/market")
  @JSExport def marketAssets(tenant: String, kind: String, query: String) =
    get[List[MarketAsset]](s"${t(tenant)}/market/assets?kind=${enc(kind)}&q=${enc(query)}")
  @JSExport def services(tenant: String) = get[List[ServiceEntry]](s"${t(tenant)}/market/services")
  @JSExport def addService(tenant: String, provider: String, category: String, contact: String, pricing: String) =
    post[ServiceProfile, MarketResult](s"${t(tenant)}/market/services", ServiceProfile(provider,category,contact,pricing))
  @JSExport def updateService(tenant: String, id: String, op: String) =
    post[Unit, MarketResult](s"${t(tenant)}/market/services/${enc(id)}/${enc(op)}", ())
  @JSExport def publishListing(tenant: String, kind: String, invoice: String, balance: Double) =
    post[PublishListing, MarketResult](s"${t(tenant)}/market", PublishListing(kind, invoice, balance.toLong))
  @JSExport def inviteFunder(tenant: String, id: String, name: String) =
    post[InviteFunder, MarketResult](s"${t(tenant)}/market/${enc(id)}/invite", InviteFunder(name))
  @JSExport def withdrawListing(tenant: String, id: String) =
    post[Unit, MarketResult](s"${t(tenant)}/market/${enc(id)}/withdraw", ())
  @JSExport def selectOffer(tenant: String, id: String, offer: String) =
    post[Unit, MarketResult](s"${t(tenant)}/market/${enc(id)}/select/${enc(offer)}", ())
  @JSExport def invoiceHtml(tenant: String, id: String): js.Promise[js.Any] = get[Html](s"${t(tenant)}/invoices/${enc(id)}/html")
  @JSExport def bankFiles(tenant: String): js.Promise[js.Any] = get[List[BankFile]](s"${t(tenant)}/bank-files")
  @JSExport def bills(tenant: String): js.Promise[js.Any] = get[List[BillRow]](s"${t(tenant)}/bills")
  @JSExport def runs(tenant: String): js.Promise[js.Any] = get[List[RunRow]](s"${t(tenant)}/runs")
  @JSExport def adviceHtml(tenant: String, paymentId: String): js.Promise[js.Any] = get[Html](s"${t(tenant)}/payments/${enc(paymentId)}/advice")
  @JSExport def template(tenant: String, docType: String): js.Promise[js.Any] = get[TemplateInfo](s"${t(tenant)}/templates/${enc(docType)}")

  /** ?k=v&... from a plain object; empty, null and undefined values are left out. */
  private def qs(query: js.UndefOr[js.Dictionary[js.Any]]): String =
    val parts = query.toOption.toList.flatMap(_.toList).collect {
      case (k, v) if v != null && !js.isUndefined(v) && v.toString.nonEmpty => s"${enc(k)}=${enc(v.toString)}"
    }
    if parts.isEmpty then "" else parts.mkString("?", "&", "")

  // ---------- needs attention, customers, credit ----------
  @JSExport def attention(tenant: String): js.Promise[js.Any] = get[Attention](s"${t(tenant)}/attention")
  /** query: { sort: churn|credit|revenue|exposure|name, churn, credit: low|medium|high, q, limit, offset } */
  @JSExport def customers(tenant: String, query: js.UndefOr[js.Dictionary[js.Any]] = js.undefined): js.Promise[js.Any] =
    get[CustomerPage](s"${t(tenant)}/customers${qs(query)}")
  @JSExport def customer(tenant: String, id: String): js.Promise[js.Any] = get[CustomerDetail](s"${t(tenant)}/customers/${enc(id)}")
  @JSExport def orders(tenant: String, status: js.UndefOr[String] = js.undefined): js.Promise[js.Any] =
    get[List[OrderRow]](s"${t(tenant)}/orders${qs(js.Dictionary[js.Any]("status" -> status.getOrElse("")))}")
  /** What-if credit check for an order of `amount` (typed in major units, e.g. "2,50,000"): nothing is created. */
  @JSExport def checkOrder(tenant: String, customerId: String, amount: String): js.Promise[js.Any] =
    Import.money(amount).filter(_ > 0) match
      case Some(c) => post[CheckOrderRequest, OrderDecision](s"${t(tenant)}/check-order", CheckOrderRequest(customerId, c))
      case None => checked(false, "bad_amount", "Type the order amount, e.g. 2,50,000.")(js.Promise.resolve[js.Any](()))
  @JSExport def overrideOrder(tenant: String, orderId: String, status: String, person: String): js.Promise[js.Any] =
    checked(Rules.validApprover(person), "person_required", "Type your name to record the decision.")(
      checked(Risk.overrideTo.contains(status), "bad_status", s"Choose one of ${Risk.overrideTo.mkString(", ")}.")(
        post[OrderOverride, ActionResult](s"${t(tenant)}/orders/${enc(orderId)}/override", OrderOverride(status, person.trim))))
  @JSExport def scoreCustomers(tenant: String): js.Promise[js.Any] = post[Unit, ActionResult](s"${t(tenant)}/risk/score", ())
  @JSExport def decideOrders(tenant: String): js.Promise[js.Any] = post[Unit, ActionResult](s"${t(tenant)}/risk/orders", ())
  @JSExport def overrideStatuses(): js.Array[String] = Risk.overrideTo.toJSArray

  // ---------- payment requests, settlement, routes ----------
  @JSExport def requests(tenant: String): js.Promise[js.Any] = get[CollectOverview](s"${t(tenant)}/requests")
  @JSExport def request(tenant: String, id: String): js.Promise[js.Any] = get[PaymentRequestDetail](s"${t(tenant)}/requests/${enc(id)}")
  private def strList(d: js.Dynamic, k: String): List[String] =
    val v = d.selectDynamic(k); if js.isUndefined(v) || v == null then Nil else v.asInstanceOf[js.Array[String]].toList
  private def optInt(d: js.Dynamic, k: String): Option[Int] = Some(str(d, k)).filter(_.nonEmpty).flatMap(_.toIntOption)
  private def newRequest(d: js.Dynamic) = NewPaymentRequest(str(d, "invoiceId"), str(d, "by"), strList(d, "modes"), optInt(d, "expiresInDays"),
    optStr(d, "purpose"), optStr(d, "licenseRef"))
  /** form: { invoiceId, by, modes: [..], expiresInDays, purpose, licenseRef } */
  @JSExport def checkRequest(form: js.Dynamic): js.Array[String] = CollectRules.checkNew(newRequest(form)).toJSArray
  @JSExport def createRequest(tenant: String, form: js.Dynamic): js.Promise[js.Any] =
    val r = newRequest(form); val e = CollectRules.checkNew(r)
    checked(e.isEmpty, "invalid", e.mkString(" "))(post[NewPaymentRequest, CreatedRequest](s"${t(tenant)}/requests", r))
  @JSExport def clearRequest(tenant: String, id: String, by: String, note: String): js.Promise[js.Any] =
    checked(Rules.validApprover(by), "person_required", "Type your name.")(
      checked(note.trim.length >= 5, "note_required", "Say what was checked.")(post[RequestAction, PaymentRequestDetail](s"${t(tenant)}/requests/${enc(id)}/clear", RequestAction(by.trim, Some(note.trim)))))
  @JSExport def cancelRequest(tenant: String, id: String, by: String): js.Promise[js.Any] =
    checked(Rules.validApprover(by), "person_required", "Type your name.")(post[RequestAction, PaymentRequestDetail](s"${t(tenant)}/requests/${enc(id)}/cancel", RequestAction(by.trim)))
  @JSExport def simulateProcessor(tenant: String, id: String, processor: String, kind: String): js.Promise[js.Any] =
    post[SimulateProcessor, ActionResult](s"${t(tenant)}/requests/${enc(id)}/simulate", SimulateProcessor(processor, kind))
  /** form: { invoiceId, amount (typed, e.g. 59,000.00), method, reference, by } */
  @JSExport def settleInvoice(tenant: String, form: js.Dynamic): js.Promise[js.Any] =
    Import.money(str(form, "amount")).filter(_ > 0) match
      case Some(c) =>
        val m = ManualSettlement(str(form, "invoiceId"), c, str(form, "method"), str(form, "reference"), str(form, "by")); val e = CollectRules.checkManual(m)
        checked(e.isEmpty, "invalid", e.mkString(" "))(post[ManualSettlement, ActionResult](s"${t(tenant)}/settle", m))
      case None => checked(false, "bad_amount", "Type the amount received, e.g. 59,000.00.")(js.Promise.resolve[js.Any](()))
  /** form: { fromCountry, toCountry, currency, amount (typed), direction, counterpartyName, counterpartyBankId, counterpartyRegion, purpose, licenseRef } */
  @JSExport def routes(tenant: String, form: js.Dynamic): js.Promise[js.Any] =
    Import.money(str(form, "amount")).filter(_ > 0) match
      case Some(c) =>
        val q = RouteQuery(str(form, "fromCountry").toUpperCase, str(form, "toCountry").toUpperCase, str(form, "currency").toUpperCase, c,
          Some(str(form, "direction")).filter(_.nonEmpty).getOrElse("pay"), optStr(form, "counterpartyName"), optStr(form, "counterpartyBankId"),
          optStr(form, "counterpartyRegion"), optStr(form, "purpose"), optStr(form, "licenseRef"))
        val e = CollectRules.checkRoute(q)
        checked(e.isEmpty, "invalid", e.mkString(" "))(post[RouteQuery, RouteAnswer](s"${t(tenant)}/routes", q))
      case None => checked(false, "bad_amount", "Type the amount, e.g. 5,000.00.")(js.Promise.resolve[js.Any](()))
  @JSExport def clearVendorRoute(tenant: String, vendorId: String, by: String, note: String): js.Promise[js.Any] =
    checked(Rules.validApprover(by), "person_required", "Type your name.")(
      post[RouteClearance, ActionResult](s"${t(tenant)}/routes/clear", RouteClearance(s"vendor:$vendorId", by.trim, note.trim)))
  /** The customer's pay page (public; the token is the key). */
  @JSExport def payPage(tenant: String, token: String): js.Promise[js.Any] = get[PublicPayPage](s"/pay/${enc(tenant)}/${enc(token)}")
  @JSExport def payModes(): js.Array[String] = CollectRules.modes.toJSArray
  @JSExport def settleMethods(): js.Array[String] = CollectRules.manualMethods.toJSArray

  // ---------- onboarding ----------
  private def str(d: js.Dynamic, k: String): String =
    val v = d.selectDynamic(k); if js.isUndefined(v) || v == null then "" else v.toString.trim
  private def optStr(d: js.Dynamic, k: String): Option[String] = Some(str(d, k)).filter(_.nonEmpty)
  private def newTenant(d: js.Dynamic) = NewTenant(str(d, "id"), str(d, "name"), str(d, "country").toUpperCase, str(d, "baseCurrency").toUpperCase,
    optStr(d, "gstin").map(_.toUpperCase), optStr(d, "pan").map(_.toUpperCase), str(d, "addressLine1"), str(d, "city"), str(d, "pin"),
    optStr(d, "stateCode").orElse(optStr(d, "gstin").map(_.take(2))), optStr(d, "upiVpa"), str(d, "invoiceTerms"))
  private def newBank(d: js.Dynamic) = NewBankAccount(str(d, "accountId").toLowerCase, str(d, "bankName"), str(d, "accountNo").replace(" ", "").toUpperCase,
    str(d, "bankId").toUpperCase, str(d, "currency").toUpperCase, Some(str(d, "channel")).filter(_.nonEmpty).getOrElse("upload"),
    d.selectDynamic("defaultForPayments").asInstanceOf[js.UndefOr[Boolean]].getOrElse(false))
  private def errorsJs(e: List[RowError]): js.Array[js.Any] = e.map(x => toJs(x)).toJSArray

  /** Field problems for the company form, the same checks the API runs: [{ field, message }]. */
  @JSExport def checkTenant(form: js.Dynamic): js.Array[js.Any] = errorsJs(Import.checkTenant(newTenant(form)))
  @JSExport def checkBankAccount(form: js.Dynamic): js.Array[js.Any] = errorsJs(Import.checkBank(newBank(form)))
  @JSExport def createTenant(form: js.Dynamic): js.Promise[js.Any] =
    val t0 = newTenant(form); val e = Import.checkTenant(t0)
    checked(e.isEmpty, "invalid", e.map(x => s"${x.field}: ${x.message}").mkString("; "))(post[NewTenant, Tenant]("/tenants", t0))
  @JSExport def addBankAccount(tenant: String, form: js.Dynamic): js.Promise[js.Any] =
    val b = newBank(form); val e = Import.checkBank(b)
    checked(e.isEmpty, "invalid", e.map(x => s"${x.field}: ${x.message}").mkString("; "))(post[NewBankAccount, OnboardingStatus](s"${t(tenant)}/bank-accounts", b))
  @JSExport def onboarding(tenant: String): js.Promise[js.Any] = get[OnboardingStatus](s"${t(tenant)}/onboarding")
  @JSExport def knownIds(tenant: String, kind: String): js.Promise[js.Any] = get[List[String]](s"${t(tenant)}/known/${enc(kind)}")
  @JSExport def importCsv(tenant: String, kind: String, csv: String): js.Promise[js.Any] =
    post[ImportRequest, ImportResult](s"${t(tenant)}/import", ImportRequest(kind, csv))
  /** Check a CSV in the browser before upload, with the import's own rules.
    * Returns { rows, columns, errors: [{ line, field, message }], preview: [ {column: value} ] (first 8 rows) }. */
  @JSExport def checkImport(kind: String, csv: String, baseCurrency: String, known: js.UndefOr[js.Array[String]] = js.undefined): js.Any =
    val (_, errors) = Import.check(kind, csv, baseCurrency, known.toOption.map(_.toSet).getOrElse(Set.empty))
    val (header, recs) = Csv.records(csv)
    js.Dynamic.literal(rows = recs.size, columns = header.toJSArray, errors = errorsJs(errors.take(200)), errorCount = errors.size,
      preview = recs.take(8).map(r => js.Dictionary(r.toSeq*)).toJSArray)
  @JSExport def importKinds(): js.Array[String] = Import.kinds.toJSArray
  @JSExport def importColumns(kind: String): js.Array[String] = Import.columns.getOrElse(kind, Nil).toJSArray
  @JSExport def importRequired(kind: String): js.Array[String] = Import.required.getOrElse(kind, Set.empty).toList.sorted.toJSArray
  @JSExport def importSample(kind: String): String = Import.samples.getOrElse(kind, "")
  @JSExport def bankChannels(): js.Array[String] = Import.channels.toJSArray
  @JSExport def isValidGstin(s: String): Boolean = Validate.gstin(s.trim.toUpperCase)

  // ---------- admin (cross-tenant; needs setAdminToken) ----------
  @JSExport def adminTenants(): js.Promise[js.Any] = get[List[TenantOverview]]("/admin/tenants")
  @JSExport def adminHealth(): js.Promise[js.Any] = get[Health]("/admin/health")
  @JSExport def adminPolicy(): js.Promise[js.Any] = get[PolicyView]("/admin/policy")
  /** query: { tenant, agent, decision, run, tool, problems: "1", limit } */
  @JSExport def adminTrace(query: js.UndefOr[js.Dictionary[js.Any]] = js.undefined): js.Promise[js.Any] = get[List[TraceRow]](s"/admin/trace${qs(query)}")
  @JSExport def adminActivity(hours: Int = 24): js.Promise[js.Any] = get[List[AgentActivity]](s"/admin/activity?hours=$hours")
  @JSExport def adminApprovals(): js.Promise[js.Any] = get[List[ApprovalRow]]("/admin/approvals")
  private def synthReq(d: js.Dynamic) =
    def int(k: String, default: Long) = Some(str(d, k).replace(",", "")).filter(_.nonEmpty).flatMap(_.toLongOption).getOrElse(default)
    SynthRequest(str(d, "tenant"), int("customers", 2000).toInt, int("months", 24).toInt, int("receipts", 1500).toInt, int("seed", 42))
  @JSExport def checkSynth(form: js.Dynamic): js.Array[String] = Admin.checkSynth(synthReq(form)).toJSArray
  @JSExport def adminSynth(form: js.Dynamic): js.Promise[js.Any] =
    val r = synthReq(form); val e = Admin.checkSynth(r)
    checked(e.isEmpty, "invalid", e.mkString("; "))(post[SynthRequest, ActionResult]("/admin/synth", r))

  // ---------- actions (each one runs an agent through the MCP gateway) ----------
  @JSExport def runCashApplication(tenant: String): js.Promise[js.Any] = post[Unit, ActionResult](s"${t(tenant)}/cash/run", ())
  @JSExport def resumeApproved(tenant: String): js.Promise[js.Any] = post[Unit, ActionResult](s"${t(tenant)}/cash/resume", ())
  @JSExport def approveCase(tenant: String, caseId: String, approver: String): js.Promise[js.Any] =
    checked(Rules.validApprover(approver), "approver_required", "Type the approver's name.")(
      post[ApproveRequest, ActionResult](s"${t(tenant)}/cases/${enc(caseId)}/approve", ApproveRequest(approver.trim)))
  @JSExport def confirmCase(tenant: String, caseId: String, person: String): js.Promise[js.Any] =
    checked(Rules.validApprover(person), "name_required", "Type your name to confirm this match.")(
      post[ApproveRequest, ActionResult](s"${t(tenant)}/cases/${enc(caseId)}/confirm", ApproveRequest(person.trim)))

  // ---------- payment detection ----------
  @JSExport def intake(tenant: String): js.Promise[js.Any] = get[IntakeOverview](s"${t(tenant)}/intake")
  private def autoModeChange(d: js.Dynamic): AutoModeChange =
    def b(k: String) = d.selectDynamic(k).asInstanceOf[js.UndefOr[Any]].toOption.filter(_ != null).map(_.asInstanceOf[Boolean])
    val c = d.selectDynamic("minConfidence").asInstanceOf[js.UndefOr[Any]].toOption.filter(v => v != null && v.toString.trim.nonEmpty)
      .flatMap(v => v.toString.trim.toDoubleOption)
    AutoModeChange(b("autoPost"), c, b("watchInbox"), str(d, "by"))
  /** Errors to show before sending a change (same rules as the server). */
  @JSExport def checkAutoMode(form: js.Dynamic): js.Array[String] = Detection.checkChange(autoModeChange(form)).toJSArray
  @JSExport def setAutoMode(tenant: String, form: js.Dynamic): js.Promise[js.Any] =
    val c = autoModeChange(form)
    val errors = Detection.checkChange(c)
    checked(errors.isEmpty, "invalid_settings", errors.mkString(" "))(call[AutoModeChange, AutoMode]("PUT", s"${t(tenant)}/intake/settings", Some(c)))
  @JSExport def rotateSecret(tenant: String, channel: String, by: String): js.Promise[js.Any] =
    checked(Rules.validApprover(by), "name_required", "Type your name: rotating a secret is audited.")(
      post[SecretRequest, ChannelSecret](s"${t(tenant)}/intake/channels/${enc(channel)}/secret", SecretRequest(by.trim)))
  @JSExport def audit(tenant: String, query: js.UndefOr[js.Dictionary[js.Any]] = js.undefined): js.Promise[js.Any] =
    get[List[AuditRow]](s"${t(tenant)}/audit${qs(query)}")
  @JSExport def adminAudit(query: js.UndefOr[js.Dictionary[js.Any]] = js.undefined): js.Promise[js.Any] = get[List[AuditRow]](s"/admin/audit${qs(query)}")
  @JSExport def auditActionLabel(action: String): String = Detection.actionLabels.getOrElse(action, action)

  @JSExport def uploadBankFile(tenant: String, name: String, content: String): js.Promise[js.Any] =
    checked(Rules.validFileName(name), "bad_file_name", "Rename the file: letters, digits, dot, dash and underscore only.")(
      checked(content.length <= Rules.maxUploadBytes, "too_large", "Bank files over 5 MB are not accepted here.")(
        post[UploadRequest, BankFile](s"${t(tenant)}/bank-files", UploadRequest(name, content))))
  @JSExport def proposeRun(tenant: String, asOf: String, executionDate: String): js.Promise[js.Any] =
    post[ProposeRequest, ActionResult](s"${t(tenant)}/runs/propose", ProposeRequest(asOf, executionDate))
  @JSExport def approveRun(tenant: String, runId: String, approver: String): js.Promise[js.Any] =
    checked(Rules.validApprover(approver), "approver_required", "Type the approver's name.")(
      post[ApproveRequest, ActionResult](s"${t(tenant)}/runs/${enc(runId)}/approve", ApproveRequest(approver.trim)))
  @JSExport def releaseRuns(tenant: String, executionDate: String): js.Promise[js.Any] =
    post[ReleaseRequest, ActionResult](s"${t(tenant)}/runs/release", ReleaseRequest(executionDate))
  @JSExport def simulateBank(tenant: String): js.Promise[js.Any] = post[Unit, ActionResult](s"${t(tenant)}/runs/simulate-bank", ())
  @JSExport def matchDebits(tenant: String): js.Promise[js.Any] = post[Unit, ActionResult](s"${t(tenant)}/runs/match-debits", ())
  @JSExport def previewTemplate(tenant: String, docType: String, body: String): js.Promise[js.Any] =
    post[TemplateDraft, Preview](s"${t(tenant)}/templates/${enc(docType)}/preview", TemplateDraft(body))
  @JSExport def saveTemplate(tenant: String, docType: String, body: String, author: String): js.Promise[js.Any] =
    checked(Rules.validApprover(author), "author_required", "Type your name to publish the template.")(
      call[TemplateSave, Preview]("PUT", s"${t(tenant)}/templates/${enc(docType)}", Some(TemplateSave(body, author.trim))))

  /** Validate in the browser with the same rule the API applies, so the person sees the problem before a round trip. */
  private def checked(ok: Boolean, code: String, message: String)(p: => js.Promise[js.Any]): js.Promise[js.Any] =
    if ok then p
    else
      val e = js.Error(message)
      e.asInstanceOf[js.Dynamic].code = code
      js.Promise.reject(e).asInstanceOf[js.Promise[js.Any]]

  // ---------- display rules, shared with the API ----------
  @JSExport def formatMoney(minor: Double, currency: String): String = Money.format(minor.toLong, currency)
  @JSExport def shortMoney(minor: Double, currency: String): String = Money.short(minor.toLong, currency)
  @JSExport def statusLabel(status: String): String = Labels.status.getOrElse(status, status.replace('_', ' '))
  @JSExport def statusTone(status: String): String = Labels.tone(status)
  @JSExport def exceptionLabel(exception: String): String = Labels.exception.getOrElse(exception, exception.replace('_', ' '))
  @JSExport def docTypeLabel(docType: String): String = Labels.docType(docType)
  @JSExport def docTypes(): js.Array[String] = Rules.docTypes.toJSArray
  @JSExport def isValidFileName(name: String): Boolean = Rules.validFileName(name)
  @JSExport def guessFormat(name: String): String = Formats.guess(name)

  @JSExport def collections(tenant: String, query: js.Dictionary[js.Any]) =
    get[CollectionsBoard](s"${t(tenant)}/collections${qs(js.defined(query))}")
  @JSExport def trail(tenant: String, invoice: String) =
    get[List[ContactEvent]](s"${t(tenant)}/collections/trail?invoice=${enc(invoice)}")
  @JSExport def saveContact(tenant: String, id: String, name: String, email: String, phone: String, consent: Boolean) =
    post[APContact,Boolean](s"${t(tenant)}/collections/contact",APContact(id,name,email,phone,consent))
  @JSExport def prepareReminder(tenant: String, invoice: String, channel: String, balance: Double, level: Int) =
    post[ReminderRequest,ReminderLink](s"${t(tenant)}/collections/prepare",ReminderRequest(invoice,channel,balance.toLong,level))
  @JSExport def reminderAction(tenant: String, op: String, id: String, key: String, message: String, email: String) =
    post[ReminderAction,Boolean](s"${t(tenant)}/collections/${enc(op)}",ReminderAction(id,key,message,email))

  @JSExport def reviewReminder(tenant: String, invoice: String, balance: Double, count: Int, reason: String) =
    post[ReviewReminder,Boolean](s"${t(tenant)}/collections/review",ReviewReminder(invoice,balance.toLong,count,reason))
  @JSExport def voiceStatus(tenant: String) = get[VoiceProfile](s"${t(tenant)}/voice")
  @JSExport def enrollVoice(tenant: String, consent: Boolean, pcm: String) =
    post[VoiceSample,Boolean](s"${t(tenant)}/voice/enroll",VoiceSample(consent,pcm))
  @JSExport def deleteVoice(tenant: String) = post[Unit,Boolean](s"${t(tenant)}/voice/delete",())
  @JSExport def previewVoice(tenant: String, language: String, level: Int, invoice: String) =
    post[VoicePreview,VoiceAudio](s"${t(tenant)}/voice/preview",VoicePreview(language,level,invoice))
