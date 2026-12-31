package i2c.server

import i2c.agents.{Db, Subscriptions}
import i2c.api.*
import Api.HttpError
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.time.Instant
import scala.util.Try
import upickle.default.*

object Billing:
  case class Payment(product: String, reference: String, start: String, end: String) derives ReadWriter

  // Only the trusted billing backend can post verified settlements or refunds.
  // One immutable period per payment line. A duplicate settlement cannot undo a refund.
  def record(auth: Option[String],event: String,body: => String): Boolean =
    val token=sys.env.getOrElse("I2C_BILLING_TOKEN","")
    if token.length<32 || !auth.exists(a=>MessageDigest.isEqual(token.getBytes(UTF_8),a.getBytes(UTF_8))) then
      throw HttpError(403,"billing_only","Billing service credentials required.")
    val p=read[Payment](body)
    def invalid = HttpError(400,"invalid_payment","Provide a module, payment reference and UTC coverage period.")
    def instant(s: String) = Try(Instant.parse(s)).toOption.filter(_.getNano==0).getOrElse(throw invalid)
    if !Subscriptions.products(p.product) || !p.reference.matches("[A-Za-z0-9._:/-]{1,160}") || !instant(p.end).isAfter(instant(p.start)) then throw invalid
    val n=Db.use(db=>Db.exec(db,"""INSERT INTO module_payments(product,payment_ref,starts_at,ends_at,revoked_at)
      VALUES (?,?,?::timestamptz,?::timestamptz,CASE WHEN ? THEN now() END)
      ON CONFLICT(product,payment_ref) DO UPDATE SET revoked_at=coalesce(module_payments.revoked_at,excluded.revoked_at)
      WHERE module_payments.starts_at=excluded.starts_at AND module_payments.ends_at=excluded.ends_at""",
      p.product,p.reference,p.start,p.end,event=="refunded"))
    if n==0 then throw HttpError(409,"payment_conflict","The payment reference already has another coverage period.")
    true

  def checkout = ujson.Obj.from(Subscriptions.products.toList.flatMap { m =>
    sys.env.get("I2C_"+m.toUpperCase+"_CHECKOUT_URL").filter(s=>Try(java.net.URI.create(s)).toOption
      .exists(u=>u.getScheme=="https" && u.getHost!=null && u.getUserInfo==null)).map(s=>m->ujson.Str(s))
  })

  def current = AccessPlan(Subscriptions.active())

  case class AccessPlan(modules: Set[String]):
    def require(product: String): Unit =
      if !modules(product) then throw HttpError(403,"subscription_required",s"An active ${product.toUpperCase} subscription is required.")
    def check(path: List[String]): Unit = path match
      case ("summary"|"attention"|"onboarding"|"bank-accounts"|"bank-files"|"import"|"market") :: _ if modules.nonEmpty =>
        if path.startsWith(List("market","services")) then require("ar")
      case ("people"|"controls"|"secrets"|"models"|"audit") :: _ => ()
      case "bookkeeping" :: _ if modules.nonEmpty => () // each side is shown only for a paid module
      case List("routes") if modules.nonEmpty => () // direction checked after decoding
      case ("bills"|"payments"|"runs"|"routes") :: _ => require("ap")
      case "templates" :: "payment_advice" :: _ => require("ap")
      case "known" :: "vendors" :: _ => require("ap")
      case _ => require("ar")
    def summary(s: Summary): Summary =
      val ar=if modules("ar") then s else s.copy(receipts=Nil,receivedByCurrency=Nil,openReceivables=Nil,tdsReceivable=Nil,deductionsOpen=Nil,customers=0)
      if modules("ap") then ar else ar.copy(billsDue=0,payablesOpen=Nil,paymentRuns=Nil,tdsPayable=Nil)
    def attention(a: Attention): Attention =
      def allowed(link: String)=modules(if link=="payables" then "ap" else "ar")
      a.copy(groups=a.groups.filter(g=>allowed(g.link)),items=a.items.filter(i=>allowed(i.link)),scoredAt=a.scoredAt.filter(_=>modules("ar")))
    def onboarding(s: OnboardingStatus): OnboardingStatus =
      val ar=if modules("ar") then s else s.copy(customers=0,invoices=0,scored=0)
      val both=if modules("ap") then ar else ar.copy(vendors=0,bills=0)
      both.copy(steps=both.steps.filter(x=>x.status match
        case "bank"|"company" => true
        case "vendors"|"bills" => modules("ap")
        case _ => modules("ar")))
