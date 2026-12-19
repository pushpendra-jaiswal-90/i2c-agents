package i2c.server

import Api.HttpError
import i2c.agents.Db
import i2c.api.*
import java.sql.{Connection, ResultSet}
import java.time.LocalDate
import java.util.UUID
import java.security.MessageDigest
import java.nio.charset.StandardCharsets.UTF_8

/** Private, indicative quotes only. Nothing here posts to either ledger. */
object Market:
  private def fresh = UUID.randomUUID().toString
  private def digest(key: String) =
    java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.getBytes(UTF_8)))
  private def missing = HttpError(404,"unavailable","This listing or invitation is unavailable.")
  private def stale = HttpError(409,"stale","The balance, eligibility or listing changed. Refresh and try again.")
  private def invalid(reason: String): Nothing = throw HttpError(400,"invalid",reason)
  private def side(kind: String) = kind match
    case "ar" => "ar"
    case "ap" | "refinance" => "ap"
    case _ => invalid("Unknown financing type")
  private def tx(f: Connection => MarketResult) = Db.use { c =>
    c.setAutoCommit(false)
    try
      val result = f(c)
      c.commit()
      result
    catch
      case e: Throwable => c.rollback(); throw e
  }
  private def record(c: Connection,t: String,who: String,event: String,id: String,detail: String = "") =
    Db.exec(c,"INSERT INTO audit_log(tenant_id,actor,action,subject,details) VALUES (?,?,?,?,?::jsonb)",
      t,who,"market."+event,id,ujson.Obj("reference" -> detail).render())
    MarketResult(id)

  private def asset(r: ResultSet) = MarketAsset(r.getString("ref"),Option(r.getString("party")).getOrElse(""),
    r.getString("currency"),r.getLong("balance"),r.getString("due"))
  def assets(t: String,kind: String,query: String) = Db.use { c =>
    Billing.current.require(side(kind))
    val term = "%" + query.take(100) + "%"
    Db.rows(c,"""SELECT * FROM market_assets a WHERE tenant_id=? AND side=? AND (?='refinance' OR due>current_date)
      AND (ref ILIKE ? OR party ILIKE ?) AND NOT EXISTS (SELECT 1 FROM market_listings l
      WHERE NOT l.withdrawn AND l.tenant_id=a.tenant_id AND
      (a.side='ar' AND l.invoice_id=a.ref OR a.side='ap' AND l.bill_id=a.ref))
      ORDER BY due,ref LIMIT 100""",t,side(kind),kind,term,term)(asset)
  }
  private def lockAsset(c: Connection,t: String,kind: String,ref: String): MarketAsset =
    Billing.current.require(side(kind))
    val source = if side(kind) == "ar" then "invoices WHERE invoice_id" else "bills WHERE bill_id"
    if Db.rows(c,s"SELECT 1 FROM $source=? AND tenant_id=? FOR UPDATE",ref,t)(_.getInt(1)).isEmpty then throw missing
    Db.rows(c,"SELECT * FROM market_assets WHERE tenant_id=? AND side=? AND ref=? AND (?='refinance' OR due>current_date)",
      t,side(kind),ref,kind)(asset).headOption.getOrElse(throw stale)

  def publish(t: String,who: String,p: PublishListing) = tx { c =>
    val a = lockAsset(c,t,p.kind,p.ref)
    if a.balance != p.balance || a.balance > 9007199254740991L then throw stale
    val id = fresh
    val ar = p.kind == "ar"
    if Db.exec(c,"""INSERT INTO market_listings(id,tenant_id,kind,invoice_id,bill_id,balance,currency,due)
        VALUES (?,?,?,?,?,?,?,?::date) ON CONFLICT DO NOTHING""",
        id,t,p.kind,if ar then a.ref else null,if ar then null else a.ref,a.balance,a.currency,a.due) != 1 then throw stale
    record(c,t,who,"listed",id,a.ref)
  }

  def listings(t: String) = Db.use { c =>
    val offers = Db.rows(c,"""SELECT o.listing_id,o.id,o.funder,o.amount,o.valid_through,o.repayment,
      CASE WHEN amount IS NULL THEN expires<=now() ELSE valid_through<current_date END
      FROM market_offers o JOIN market_listings l ON o.listing_id=l.id WHERE l.tenant_id=? AND NOT l.withdrawn
      ORDER BY o.funder""",t)(r => r.getString(1) -> MarketOffer(r.getString(2),r.getString(3),r.getLong(4),
        Option(r.getString(5)).getOrElse(""),Option(r.getString(6)).getOrElse(""),r.getBoolean(7))).groupMap(_._1)(_._2)
    Db.rows(c,"""SELECT l.*,coalesce(l.invoice_id,l.bill_id) AS ref,a.party,
        CASE WHEN l.selected IS NOT NULL THEN 'selected' WHEN a.ref IS NULL THEN 'stale' ELSE 'open' END AS state
        FROM market_listings l LEFT JOIN market_assets a ON a.tenant_id=l.tenant_id
          AND (a.side='ar' AND a.ref=l.invoice_id OR a.side='ap' AND a.ref=l.bill_id)
          AND a.balance=l.balance AND a.currency=l.currency AND a.due=l.due AND (l.kind='refinance' OR a.due>current_date)
        WHERE l.tenant_id=? AND NOT l.withdrawn ORDER BY l.created_at DESC""",t) { r =>
      val id = r.getString("id")
      MarketListing(id,r.getString("kind"),asset(r),r.getString("state"),
        Option(r.getString("selected")).getOrElse(""),offers.getOrElse(id,Nil))
    }
  }

  private def active(c: Connection,t: String,id: String): QuoteWindow =
    val (kind,ref,balance,currency,due,today) = Db.rows(c,"""SELECT kind,coalesce(invoice_id,bill_id),balance,currency,due,current_date
      FROM market_listings WHERE tenant_id=? AND id=? AND NOT withdrawn AND selected IS NULL FOR UPDATE""",t,id)(
      r => (r.getString(1),r.getString(2),r.getLong(3),r.getString(4),r.getString(5),r.getString(6))).headOption.getOrElse(throw missing)
    val a = lockAsset(c,t,kind,ref)
    if a.balance != balance || a.currency != currency || a.due != due then throw stale
    QuoteWindow(kind,currency,balance,due,today)

  def invite(t: String,who: String,id: String,p: InviteFunder) = tx { c =>
    active(c,t,id)
    if p.funder.trim.isEmpty || p.funder.length>100 then invalid("Enter a funder name.")
    val key = fresh + fresh
    val offer = fresh
    Db.exec(c,"INSERT INTO market_offers(id,listing_id,funder,key_hash) VALUES (?,?,?,?)",offer,id,p.funder.trim,digest(key))
    record(c,t,who,"invited",id,offer)
    MarketResult(key)
  }
  def withdraw(t: String,who: String,id: String) = tx { c =>
    val kind=Db.rows(c,"SELECT kind FROM market_listings WHERE tenant_id=? AND id=? FOR UPDATE",t,id)(_.getString(1)).headOption.getOrElse(throw missing)
    Billing.current.require(side(kind))
    if Db.exec(c,"UPDATE market_listings SET withdrawn=true WHERE tenant_id=? AND id=? AND selected IS NULL AND NOT withdrawn",t,id)!=1 then throw missing
    record(c,t,who,"withdrawn",id)
  }
  def select(t: String,who: String,id: String,offer: String) = tx { c =>
    active(c,t,id)
    if Db.exec(c,"""UPDATE market_listings SET selected=? WHERE tenant_id=? AND id=? AND EXISTS
      (SELECT 1 FROM market_offers WHERE listing_id=? AND id=? AND amount IS NOT NULL AND valid_through>=current_date)""",
      offer,t,id,id,offer)!=1 then throw stale
    record(c,t,who,"selected",id,offer)
  }

  private def resolve(c: Connection,auth: Option[String]) =
    val key = auth.filter(_.startsWith("Bearer ")).map(_.drop(7)).getOrElse(throw missing)
    Db.rows(c,"""SELECT l.tenant_id,l.id,o.id FROM market_offers o JOIN market_listings l ON l.id=o.listing_id
      WHERE o.key_hash=? AND o.expires>now() AND o.amount IS NULL""",digest(key))(
      r => (r.getString(1),r.getString(2),r.getString(3))).headOption.getOrElse(throw missing)
  def invitation(auth: Option[String]) = Db.use { c =>
    c.setAutoCommit(false)
    val (t,id,_) = resolve(c,auth)
    val window = active(c,t,id)
    c.commit()
    window
  }
  def submit(auth: Option[String],p: QuoteTerms) = tx { c =>
    val (t,id,offer) = resolve(c,auth)
    val w = active(c,t,id)
    def date(s: String) = scala.util.Try(LocalDate.parse(s)).toOption.getOrElse(invalid("Use a valid date."))
    val today = date(w.today)
    val due = date(w.due)
    val valid = date(p.validThrough)
    if valid.isBefore(today) || p.amount<=0 || p.amount>9007199254740991L then invalid("Invalid amount or expired quote.")
    val repayment = if w.kind=="refinance" then
      val end = date(p.repayment)
      if !end.isAfter(due) || !end.isAfter(valid) || p.amount<w.balance then invalid("Repayment must cover the balance and fall after maturity and quote expiry.")
      end
    else
      if !valid.isBefore(due) || p.amount>=w.balance then invalid("Enter discounted proceeds and an expiry before maturity.")
      null
    if Db.exec(c,"UPDATE market_offers SET amount=?,valid_through=?,repayment=? WHERE id=? AND amount IS NULL AND expires>now()",
      p.amount,valid,repayment,offer)!=1 then throw missing
    record(c,t,"invitation:"+offer,"quoted",id,offer)
    MarketResult(offer)
  }

  def services(t: String) = Db.use { c =>
    Db.rows(c,"SELECT id,provider,category,contact,pricing,shortlisted FROM market_services WHERE tenant_id=? ORDER BY shortlisted DESC,provider",t)(
      r => ServiceEntry(r.getString(1),ServiceProfile(r.getString(2),r.getString(3),r.getString(4),r.getString(5)),r.getBoolean(6)))
  }
  def addService(t: String,who: String,s: ServiceProfile) = tx { c =>
    if !Set("CA","Collections","Reconciliation","Disputes")(s.category) ||
        List(s.provider,s.contact,s.pricing).exists(x => x.trim.isEmpty || x.length>180) then invalid("Enter a provider, contact and fee description.")
    val id = fresh
    Db.exec(c,"INSERT INTO market_services(id,tenant_id,provider,category,contact,pricing) VALUES (?,?,?,?,?,?)",
      id,t,s.provider.trim,s.category,s.contact.trim,s.pricing.trim)
    record(c,t,who,"provider_added",id,s.provider)
  }
  def updateService(t: String,who: String,id: String,op: String) = tx { c =>
    val n = op match
      case "remove" => Db.exec(c,"DELETE FROM market_services WHERE tenant_id=? AND id=?",t,id)
      case "save" | "unsave" => Db.exec(c,"UPDATE market_services SET shortlisted=? WHERE tenant_id=? AND id=?",op=="save",t,id)
      case _ => throw missing
    if n!=1 then throw missing
    record(c,t,who,"provider_"+op,id)
  }
