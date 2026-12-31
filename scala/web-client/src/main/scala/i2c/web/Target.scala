package i2c.web

import i2c.api.*
import org.scalajs.dom
import scala.concurrent.{ExecutionContext, Future}
import scala.scalajs.concurrent.JSExecutionContext
import scala.scalajs.js
import scala.scalajs.js.JSConverters.*
import scala.scalajs.js.annotation.{JSExport, JSExportTopLevel}
import upickle.default.{ReadWriter, write}

/** Browser binding for the target-architecture routes (trust controls, deductions, unapplied cash, invoice quality,
  * customer memory, credit, forecast, remittances, investigations, replies, integrations, connectors, secrets, people,
  * practice edition). Request bodies are the shared `i2c.api` case classes, so the browser sends exactly what the API
  * reads, and form checks use the same `TargetRules` as the server. Responses are passed to React as plain objects. */
@JSExportTopLevel("Target")
object Target:
  private given ExecutionContext = JSExecutionContext.queue
  private val base = "/api"

  private def call(method: String, path: String, body: Option[String]): js.Promise[js.Any] =
    val init = new dom.RequestInit {}
    init.method = method.asInstanceOf[dom.HttpMethod]
    init.headers = js.Dictionary("Accept" -> "application/json", "Content-Type" -> "application/json")
    body.foreach(b => init.body = b)
    val f: Future[js.Any] =
      for
        resp <- dom.fetch(s"$base$path", init).toFuture
        text <- resp.text().toFuture
      yield
        val parsed: js.Any = if text.isEmpty then null else scala.util.Try(js.JSON.parse(text)).getOrElse(text)
        if resp.ok then parsed
        else
          val d = parsed.asInstanceOf[js.Dynamic]
          val msg = scala.util.Try(d.message.asInstanceOf[String]).toOption.filter(_ != null).getOrElse(s"HTTP ${resp.status}")
          val e = js.Error(msg)
          e.asInstanceOf[js.Dynamic].code = scala.util.Try(d.error.asInstanceOf[String]).toOption.orNull
          e.asInstanceOf[js.Dynamic].status = resp.status
          throw js.JavaScriptException(e)
    f.toJSPromise

  private def get(path: String) = call("GET", path, None)
  private def post[B: ReadWriter](path: String, b: B) = call("POST", path, Some(write(b)))
  private def post0(path: String) = call("POST", path, Some("{}"))
  private def put[B: ReadWriter](path: String, b: B) = call("PUT", path, Some(write(b)))
  private def enc(s: String) = js.URIUtils.encodeURIComponent(s)
  private def t(tenant: String) = s"/t/${enc(tenant)}"
  private def opt(s: js.UndefOr[String]): Option[String] = s.toOption.filter(x => x != null && x.nonEmpty)
  private def q(pairs: (String, js.UndefOr[String])*) =
    val kv = pairs.flatMap((k, v) => opt(v).map(x => s"$k=${enc(x)}"))
    if kv.isEmpty then "" else kv.mkString("?", "&", "")

  // ---------- rules shared with the server ----------
  @JSExport def ladder(): js.Array[String] = TargetRules.ladder.toJSArray
  @JSExport def modules(): js.Array[String] = TargetRules.modules.toJSArray
  @JSExport def factKeys(): js.Array[String] = (TargetRules.factKeys :+ "legal_hold").distinct.toJSArray
  @JSExport def roles(): js.Array[String] = TargetRules.roles.toJSArray
  @JSExport def services(): js.Array[String] = TargetRules.practiceServices.toJSArray
  @JSExport def passwordProblems(pw: String): js.Array[String] = TargetRules.passwordProblems(pw).toJSArray
  @JSExport def userProblems(id: String, name: String, role: String, password: String): js.Array[String] =
    TargetRules.checkUser(NewUser(id, name, role, password)).toJSArray
  @JSExport def clientProblems(name: String, pan: String, gstin: String): js.Array[String] =
    TargetRules.checkClient(NewClient(name, Option(pan), Option(gstin), None, None, true)).toJSArray
  @JSExport def billFigures(feePaise: Double, deductsTds: Boolean): js.Dictionary[Double] =
    val (gst, tds, expected) = TargetRules.billFigures(feePaise.toLong, deductsTds)
    js.Dictionary("gst" -> gst.toDouble, "total" -> (feePaise + gst), "tds" -> tds.toDouble, "expected" -> expected.toDouble)

  // ---------- controls ----------
  @JSExport def controls(tenant: String) = get(s"${t(tenant)}/controls")
  @JSExport def proposePolicy(tenant: String, patchJson: String, reason: String) =
    post(s"${t(tenant)}/controls/policy", PolicyChange(ujson.read(patchJson), reason))
  @JSExport def killSwitch(tenant: String, module: String, on: Boolean, reason: String) = post(s"${t(tenant)}/controls/kill/${enc(module)}", Switch(on, reason))
  @JSExport def freeze(tenant: String, active: Boolean, until: js.UndefOr[String], reason: String) =
    post(s"${t(tenant)}/controls/freeze", Freeze(active, opt(until), reason))
  @JSExport def decideChange(tenant: String, id: String, verb: String) = post(s"${t(tenant)}/controls/changes/${enc(id)}/${enc(verb)}", Decision(None))
  @JSExport def auditVerify(tenant: String) = get(s"${t(tenant)}/audit/verify")
  @JSExport def caseControls(tenant: String, caseId: String) = get(s"${t(tenant)}/cases/${enc(caseId)}/controls")
  @JSExport def models(tenant: String) = get(s"${t(tenant)}/models")
  @JSExport def evaluation(tenant: String) = get(s"${t(tenant)}/evaluation")
  @JSExport def runEvaluation(tenant: String) = post0(s"${t(tenant)}/evaluation/run")

  // ---------- cash: investigations, unapplied, remittances ----------
  @JSExport def investigate(tenant: String, caseId: String) = post0(s"${t(tenant)}/cases/${enc(caseId)}/investigate")
  @JSExport def adopt(tenant: String, caseId: String) = post0(s"${t(tenant)}/cases/${enc(caseId)}/adopt")
  @JSExport def unapplied(tenant: String) = get(s"${t(tenant)}/unapplied")
  @JSExport def reapply(tenant: String, ref: String, invoiceId: String, amountCents: Double) =
    post(s"${t(tenant)}/unapplied/${enc(ref)}/reapply", Reapply(invoiceId, amountCents.toLong))
  @JSExport def askRefund(tenant: String, ref: String, amountCents: Double, reason: String) =
    post(s"${t(tenant)}/unapplied/${enc(ref)}/refund", RefundAsk(amountCents.toLong, reason))
  @JSExport def decideRefund(tenant: String, id: String, verb: String) = post0(s"${t(tenant)}/refunds/${enc(id)}/${enc(verb)}")
  @JSExport def remittances(tenant: String) = get(s"${t(tenant)}/remittances")
  @JSExport def uploadRemittance(tenant: String, name: String, content: String, base64: Boolean) =
    post(s"${t(tenant)}/remittances", FileUpload(name, content, base64))
  @JSExport def fixField(tenant: String, taskId: String, corrected: js.UndefOr[String]) =
    post(s"${t(tenant)}/remittances/tasks/${enc(taskId)}", FieldFix(opt(corrected)))

  // ---------- deductions, invoice quality, memory, credit, forecast ----------
  @JSExport def deductions(tenant: String, status: js.UndefOr[String] = js.undefined) = get(s"${t(tenant)}/deductions${q("status" -> status)}")
  @JSExport def runDeductions(tenant: String) = post0(s"${t(tenant)}/deductions/run")
  @JSExport def deductionAction(tenant: String, id: String, action: String, note: js.UndefOr[String]) =
    post(s"${t(tenant)}/deductions/${enc(id)}/${enc(action)}", Decision(opt(note)))
  @JSExport def invoiceQuality(tenant: String, status: js.UndefOr[String] = js.undefined) = get(s"${t(tenant)}/invoice-quality${q("status" -> status)}")
  @JSExport def checkRecent(tenant: String) = post0(s"${t(tenant)}/invoice-quality/check-recent")
  @JSExport def releaseInvoice(tenant: String, id: String, overrideReason: js.UndefOr[String]) =
    post(s"${t(tenant)}/invoice-quality/${enc(id)}/release", Release(opt(overrideReason)))
  @JSExport def memory(tenant: String, customer: js.UndefOr[String] = js.undefined, status: js.UndefOr[String] = js.undefined) =
    get(s"${t(tenant)}/memory${q("customer" -> customer, "status" -> status)}")
  @JSExport def suggestFact(tenant: String, customer: String, key: String, value: String) = post(s"${t(tenant)}/memory", NewFact(customer, key, value))
  @JSExport def decideFact(tenant: String, id: Double, verb: String) = post0(s"${t(tenant)}/memory/${id.toLong}/${enc(verb)}")
  @JSExport def credit(tenant: String, status: js.UndefOr[String] = js.undefined) = get(s"${t(tenant)}/credit${q("status" -> status)}")
  @JSExport def proposeCredit(tenant: String) = post0(s"${t(tenant)}/credit/propose")
  @JSExport def decideCredit(tenant: String, id: String, verb: String, limitCents: js.UndefOr[Double]) =
    post(s"${t(tenant)}/credit/${enc(id)}/${enc(verb)}", CreditDecision(limitCents.toOption.map(_.toLong)))
  @JSExport def bureau(tenant: String) = get(s"${t(tenant)}/bureau")
  @JSExport def forecast(tenant: String) = get(s"${t(tenant)}/forecast")
  @JSExport def runForecast(tenant: String) = post0(s"${t(tenant)}/forecast/run")
  @JSExport def worklist(tenant: String) = get(s"${t(tenant)}/worklist")
  @JSExport def replies(tenant: String, status: js.UndefOr[String] = js.undefined) = get(s"${t(tenant)}/replies${q("status" -> status)}")
  @JSExport def readReply(tenant: String, sender: String, subject: String, body: String) = post(s"${t(tenant)}/replies", NewReply(sender, subject, body))
  @JSExport def decideReply(tenant: String, id: String, verb: String, intent: js.UndefOr[String], promised: js.UndefOr[String]) =
    post(s"${t(tenant)}/replies/${enc(id)}/${enc(verb)}", ReplyDecision(opt(intent), opt(promised)))
  @JSExport def messages(tenant: String) = get(s"${t(tenant)}/messages")
  @JSExport def sendMessage(tenant: String, channel: String, customerId: js.UndefOr[String], recipient: String, text: String) =
    call("POST", s"${t(tenant)}/messages", Some(ujson.Obj("channel" -> channel, "customerId" -> customerId.toOption.filter(_.nonEmpty).map(ujson.Str(_)).getOrElse(ujson.Null),
      "recipient" -> recipient, "text" -> text).render()))

  // ---------- integrations, secrets, people ----------
  @JSExport def integrations(tenant: String) = get(s"${t(tenant)}/integrations")
  @JSExport def addWebhook(tenant: String, url: String, types: js.Array[String]) = post(s"${t(tenant)}/integrations/webhooks", NewWebhook(url, types.toList))
  @JSExport def setWebhook(tenant: String, id: String, on: Boolean) = post0(s"${t(tenant)}/integrations/webhooks/${enc(id)}/${if on then "enable" else "disable"}")
  @JSExport def replayDelivery(tenant: String, eventId: Double, subId: String) = post0(s"${t(tenant)}/integrations/deliveries/${eventId.toLong}/${enc(subId)}/replay")
  @JSExport def journal(tenant: String, day: String, dryRun: Boolean) = post(s"${t(tenant)}/integrations/journal", JournalRequest(day, dryRun))
  @JSExport def connectors(tenant: String) = get(s"${t(tenant)}/integrations/connectors")
  @JSExport def putConnector(tenant: String, id: String, kind: String, mode: String, configJson: String) =
    call("PUT", s"${t(tenant)}/integrations/connectors/${enc(id)}", Some(ujson.Obj("kind" -> kind, "mode" -> mode, "config" -> ujson.read(configJson)).render()))
  @JSExport def runConnector(tenant: String, id: String) = post0(s"${t(tenant)}/integrations/connectors/${enc(id)}/run")
  @JSExport def setConnector(tenant: String, id: String, on: Boolean) = post0(s"${t(tenant)}/integrations/connectors/${enc(id)}/${if on then "enable" else "disable"}")
  // ---------- bookkeeping: Tally and MCSCA books against AR and AP ----------
  @JSExport def bookkeeping(tenant: String) = get(s"${t(tenant)}/bookkeeping")
  @JSExport def syncBooks(tenant: String, id: String) = post0(s"${t(tenant)}/bookkeeping/${enc(id)}/sync")
  @JSExport def previewVouchers(tenant: String, id: String) = post0(s"${t(tenant)}/bookkeeping/${enc(id)}/preview")
  @JSExport def exportVouchers(tenant: String, id: String, only: js.UndefOr[js.Array[String]] = js.undefined) =
    call("POST", s"${t(tenant)}/bookkeeping/${enc(id)}/export", Some(ujson.Obj("only" -> ujson.Arr.from(only.toOption.map(_.toList).getOrElse(Nil).map(ujson.Str(_)))).render()))
  @JSExport def secrets(tenant: String) = get(s"${t(tenant)}/secrets")
  @JSExport def putSecret(tenant: String, name: String, value: String) = put(s"${t(tenant)}/secrets/${enc(name)}", SecretValue(value))
  @JSExport def deleteSecret(tenant: String, name: String) = call("DELETE", s"${t(tenant)}/secrets/${enc(name)}", None)
  @JSExport def people(tenant: String) = get(s"${t(tenant)}/people")
  @JSExport def addPerson(tenant: String, id: String, name: String, role: String, password: String) = post(s"${t(tenant)}/people", NewUser(id, name, role, password))
  @JSExport def changePerson(tenant: String, id: String, role: js.UndefOr[String], password: js.UndefOr[String], disabled: js.UndefOr[Boolean]) =
    post(s"${t(tenant)}/people/${enc(id)}", UserChange(opt(role), opt(password), disabled.toOption))

  // ---------- practice edition ----------
  @JSExport def practice(tenant: String, section: String, status: js.UndefOr[String] = js.undefined, client: js.UndefOr[String] = js.undefined) =
    get(s"${t(tenant)}/practice/${enc(section)}${q("status" -> status, "client" -> client)}")
  @JSExport def addClient(tenant: String, name: String, pan: String, gstin: String, email: String, phone: String, deductsTds: Boolean) =
    post(s"${t(tenant)}/practice/clients", NewClient(name, Option(pan).filter(_.nonEmpty), Option(gstin).filter(_.nonEmpty), Option(email).filter(_.nonEmpty),
      Option(phone).filter(_.nonEmpty), deductsTds))
  @JSExport def addBill(tenant: String, clientId: String, service: String, feePaise: Double, billDate: js.UndefOr[String], termsDays: Int) =
    post(s"${t(tenant)}/practice/bills", NewBill(clientId, service, feePaise.toLong, opt(billDate), termsDays))
  @JSExport def writeOff(tenant: String, billId: String, reason: String) = post(s"${t(tenant)}/practice/bills/${enc(billId)}/write-off", WriteOff(reason))
  @JSExport def importStatement(tenant: String, name: String, content: String) = post(s"${t(tenant)}/practice/statement", FileUpload(name, content, false))
  @JSExport def allocate(tenant: String, receiptId: String, clientId: String, allocations: js.Array[js.Dynamic]) =
    post(s"${t(tenant)}/practice/receipts/${enc(receiptId)}/allocate", Allocate(clientId, allocations.toList.map(a =>
      Allocation(a.billId.asInstanceOf[String], a.cashPaise.asInstanceOf[Double].toLong, a.tdsPaise.asInstanceOf[Double].toLong))))
  @JSExport def copied(tenant: String, clientId: String, tone: String, text: String) = post(s"${t(tenant)}/practice/follow-up/copied", Copied(clientId, tone, text))
  @JSExport def confirmReminder(tenant: String, clientId: String, tone: String, text: String) = post(s"${t(tenant)}/practice/follow-up/sent", Copied(clientId, tone, text))
  @JSExport def promise(tenant: String, clientId: String, date: String, amountPaise: Double, note: js.UndefOr[String]) =
    post(s"${t(tenant)}/practice/promises", NewPromise(clientId, date, amountPaise.toLong, opt(note)))
  @JSExport def import26AS(tenant: String, name: String, content: String) = post(s"${t(tenant)}/practice/tds/import", FileUpload(name, content, false))
  @JSExport def mapDeductor(tenant: String, tan: String, clientId: String) = post(s"${t(tenant)}/practice/tds/map", MapDeductor(tan, clientId))
