package i2c.api

import upickle.default.ReadWriter

/** Request bodies for the target-architecture features (trust controls, deductions, unapplied cash, invoice quality,
  * customer memory, credit, forecast, integrations, people, practice edition). Shared by the JVM API and the Scala.js
  * client, so the browser checks a form with the same rules the server applies. Responses of these routes are JSON
  * objects described next to each route in TargetApi. */

final case class Login(username: String, password: String) derives ReadWriter
final case class PolicyChange(patch: ujson.Value, reason: String) derives ReadWriter
final case class Decision(note: Option[String] = None) derives ReadWriter
final case class Switch(on: Boolean, reason: String) derives ReadWriter
final case class Freeze(active: Boolean, until: Option[String], reason: String) derives ReadWriter
final case class Reapply(invoiceId: String, amountCents: Long) derives ReadWriter
final case class RefundAsk(amountCents: Long, reason: String) derives ReadWriter
final case class Release(overrideReason: Option[String]) derives ReadWriter
final case class NewFact(customerId: String, key: String, value: String) derives ReadWriter
final case class CreditDecision(limitCents: Option[Long]) derives ReadWriter
final case class FileUpload(name: String, content: String, base64: Boolean = false) derives ReadWriter
final case class FieldFix(corrected: Option[String]) derives ReadWriter
final case class NewWebhook(url: String, types: List[String]) derives ReadWriter
final case class JournalRequest(day: String, dryRun: Boolean) derives ReadWriter
final case class NewUser(id: String, name: String, role: String, password: String) derives ReadWriter
final case class SecretValue(value: String) derives ReadWriter
final case class NewReply(sender: String, subject: String, body: String) derives ReadWriter
final case class ReplyDecision(intent: Option[String] = None, promised: Option[String] = None) derives ReadWriter
final case class UserChange(role: Option[String] = None, password: Option[String] = None, disabled: Option[Boolean] = None) derives ReadWriter
final case class NewClient(name: String, pan: Option[String], gstin: Option[String], email: Option[String], phone: Option[String], deductsTds: Boolean) derives ReadWriter
final case class NewBill(clientId: String, service: String, feePaise: Long, billDate: Option[String], termsDays: Int) derives ReadWriter
final case class Allocation(billId: String, cashPaise: Long, tdsPaise: Long) derives ReadWriter
final case class Allocate(clientId: String, allocations: List[Allocation]) derives ReadWriter
final case class Copied(clientId: String, tone: String, text: String) derives ReadWriter
final case class NewPromise(clientId: String, date: String, amountPaise: Long, note: Option[String]) derives ReadWriter
final case class WriteOff(reason: String) derives ReadWriter
final case class MapDeductor(tan: String, clientId: String) derives ReadWriter

object TargetRules:
  val ladder = List("shadow", "suggest", "auto_review", "auto")
  val modules = List("cash_application", "deductions", "collections", "credit", "invoice_quality", "practice")
  val factKeys = List("payer_alias", "remit_style", "strategic_account", "contact_preference", "dispute_pattern", "note")
  val practiceServices = List("audit", "tax_return", "gst_filing", "roc_filing", "advisory", "legal_opinion", "litigation", "retainer", "other")
  val roles = List("cash_analyst", "deductions_analyst", "collector", "credit_manager", "billing_specialist", "ar_manager", "controller",
    "ai_engineer", "platform_admin", "owner", "partner", "accounts_executive")

  def passwordProblems(pw: String): List[String] =
    List(Option.when(pw.length < 12)("at least 12 characters"), Option.when(pw.toLowerCase == pw || pw.toUpperCase == pw)("upper and lower case letters"),
      Option.when(!pw.exists(_.isDigit))("a digit")).flatten

  def checkUser(u: NewUser): List[String] =
    List(Option.when(!u.id.trim.toLowerCase.matches("[a-z0-9._-]{3,40}"))("sign-in name: 3 to 40 letters, digits, dot, dash or underscore"),
      Option.when(u.name.trim.length < 2)("a display name"), Option.when(!roles.contains(u.role))("a role")).flatten ++ passwordProblems(u.password)

  def checkClient(c: NewClient): List[String] =
    List(Option.when(c.name.trim.length < 2)("a client name"),
      Option.when(c.pan.exists(p => p.nonEmpty && !p.toUpperCase.matches("[A-Z]{5}[0-9]{4}[A-Z]")))("PAN looks like ABCDE1234F"),
      Option.when(c.gstin.exists(g => g.nonEmpty && !g.toUpperCase.matches("[0-9]{2}[A-Z]{5}[0-9]{4}[A-Z][0-9A-Z]Z[0-9A-Z]")))("GSTIN has 15 characters")).flatten

  /** Fee, GST at 18% and TDS at 10% (194J) in paise, as the bill will be raised. */
  def billFigures(feePaise: Long, deductsTds: Boolean): (Long, Long, Long) =
    val gst = feePaise * 1800 / 10000
    val tds = if deductsTds then feePaise * 1000 / 10000 else 0L
    (gst, tds, feePaise + gst - tds)
