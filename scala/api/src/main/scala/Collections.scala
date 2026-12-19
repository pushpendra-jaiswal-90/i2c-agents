package i2c.server

import Api.HttpError
import i2c.api.*
import i2c.agents.Db
import java.net.URI
import java.net.http.{HttpClient,HttpRequest,HttpResponse}
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.sql.{Connection,ResultSet}
import java.time.{Duration,LocalDate}
import java.util.UUID
import scala.util.Try

object Collections:
  private val publicUrl = sys.env.getOrElse("I2C_PUBLIC_URL","").stripSuffix("/")
  private val from = sys.env.getOrElse("I2C_EMAIL_FROM","")
  private val secret = sys.env.getOrElse("RESEND_API_KEY","")
  private val enabled = from.nonEmpty && secret.nonEmpty && publicUrl.startsWith("https://")
  private def hash(key: String) = java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.getBytes(UTF_8)))
  private def absent = HttpError(404,"unavailable","This invoice or reply link is unavailable.")
  private def conflict = HttpError(409,"changed","The invoice or reminder changed. Refresh before contacting AP.")
  private def invalid(msg: String): Nothing = throw HttpError(400,"invalid",msg)
  private def str(r: ResultSet,key: String) = Option(r.getString(key)).getOrElse("")
  private def tx[A](f: Connection => A): A = Db.use { db =>
    db.setAutoCommit(false)
    try
      val value = f(db)
      db.commit()
      value
    catch
      case e: Throwable => db.rollback(); throw e
  }
  private def audit(db: Connection,t: String,actor: String,action: String,ref: String): Unit =
    Db.exec(db,"INSERT INTO audit_log(tenant_id,actor,action,subject) VALUES (?,?,?,?)",t,actor,"collections."+action,ref)

  def board(t: String,q: Map[String,String]) = Db.use { db =>
    val company = Api.tenant(t)
    val search = "%"+q.getOrElse("q","").trim.take(100)+"%"
    val filter = q.getOrElse("status","")
    val offset = q.get("offset").flatMap(_.toIntOption).getOrElse(0).max(0)
    val rows = Db.rows(db,"""WITH latest AS (
      SELECT DISTINCT ON(invoice_id) invoice_id,reply,promised FROM ar_reminders
      WHERE tenant_id=? AND responded IS NOT NULL ORDER BY invoice_id,responded DESC
    ), touched AS (
      SELECT invoice_id,max(coalesce(sent_at,created)) AS last_contact FROM ar_reminders WHERE tenant_id=?
      AND (state IN ('accepted','confirmed') OR responded IS NOT NULL) GROUP BY invoice_id
    ), followup AS (
      SELECT i.invoice_id,i.customer_id,c.name,i.currency,i.open_cents,i.due_date,current_date-i.due_date AS late,
        a.contact,coalesce(a.email,c.email) AS email,a.phone,a.whatsapp_ok,r.credit_band,l.promised,
        to_char(h.last_contact,'YYYY-MM-DD HH24:MI') AS last_contact,
        CASE WHEN i.open_cents=0 THEN 'settled' WHEN l.reply='promise' AND l.promised<current_date THEN 'missed'
          WHEN l.reply IS NOT NULL THEN l.reply WHEN i.due_date<current_date THEN 'overdue' ELSE 'upcoming' END AS status,
        count(*) FILTER(WHERE i.open_cents>0 AND l.reply='promise' AND l.promised<current_date) OVER (PARTITION BY i.customer_id) AS missed,
        count(*) FILTER(WHERE i.open_cents>0 AND l.reply='dispute') OVER (PARTITION BY i.customer_id) AS disputes
      FROM invoices i JOIN customers c USING(tenant_id,customer_id)
      LEFT JOIN ar_contacts a USING(tenant_id,customer_id) LEFT JOIN risk_scores r USING(tenant_id,customer_id)
      LEFT JOIN latest l USING(invoice_id) LEFT JOIN touched h USING(invoice_id)
      WHERE i.tenant_id=? AND (i.open_cents>0 OR ?='settled')
    ) SELECT *,count(*) OVER() AS total FROM followup
      WHERE (name ILIKE ? OR invoice_id ILIKE ? OR customer_id ILIKE ?) AND ((?='' AND open_cents>0) OR status=? OR (?='late' AND late>0 AND open_cents>0))
      ORDER BY CASE status WHEN 'missed' THEN 0 WHEN 'dispute' THEN 1 WHEN 'paid' THEN 2 ELSE 3 END,due_date,invoice_id
      LIMIT 50 OFFSET ?""",t,t,t,filter,search,search,search,filter,filter,filter,offset){r =>
      val contact = APContact(str(r,"customer_id"),str(r,"contact"),str(r,"email"),str(r,"phone"),r.getBoolean("whatsapp_ok"))
      val total = r.getInt("total")
      val row = FollowUp(str(r,"invoice_id"),str(r,"name"),contact,str(r,"currency"),r.getLong("open_cents"),
        str(r,"due_date"),r.getInt("late"),str(r,"status"),str(r,"promised"),str(r,"last_contact"),str(r,"credit_band"),
        r.getInt("missed"),r.getInt("disputes"), FollowUpPolicy.empty)
      (total,row)
    }
    val plans = FollowUpPolicy.plans(db,t,rows.map(_._2.invoice))
    val stats = Db.rows(db,"""WITH latest AS (
      SELECT DISTINCT ON(invoice_id) invoice_id,reply,promised FROM ar_reminders WHERE tenant_id=? AND responded IS NOT NULL
      ORDER BY invoice_id,responded DESC)
      SELECT count(*) FILTER(WHERE open_cents>0 AND due_date<current_date),
        count(*) FILTER(WHERE open_cents>0 AND reply='promise' AND promised<current_date),
        count(*) FILTER(WHERE open_cents>0 AND reply='dispute')
      FROM invoices LEFT JOIN latest USING(invoice_id) WHERE tenant_id=?""",t,t)(r => (1 to 3).map(r.getInt(_))).head
    val periods = Db.rows(db,"""WITH periods AS (
      SELECT current_date-29-30*n AS first_day,current_date-30*n AS last_day FROM generate_series(0,2) n)
      SELECT first_day,last_day,count(i.invoice_id),count(*) FILTER(WHERE i.paid_at<=i.due_date)
      FROM periods LEFT JOIN invoices i ON i.tenant_id=? AND i.open_cents=0 AND i.paid_at BETWEEN first_day AND last_day
      GROUP BY first_day,last_day ORDER BY first_day""",t)(r => PaymentPeriod(r.getString(1),r.getString(2),r.getInt(3),r.getInt(4)))
    val paid = periods.map(_.paid).sum
    val (sent,replies) = Db.rows(db,"""SELECT count(*) FILTER(WHERE state IN ('confirmed','accepted') OR responded IS NOT NULL),
      count(responded) FROM ar_reminders WHERE tenant_id=? AND created>=current_date-89""",t)(r => (r.getInt(1),r.getInt(2))).head
    CollectionsBoard(company.name,company.baseCurrency,enabled,rows.map((_,r) => r.copy(plan=plans(r.invoice))),rows.headOption.fold(0)(_._1),
      stats(0),stats(1),stats(2),paid,paid-periods.map(_.onTime).sum,sent,replies,periods)
  }

  def trail(t: String,invoice: String) = Db.use { db =>
    Db.rows(db,"""SELECT id,actor,channel,tone,to_char(created,'YYYY-MM-DD HH24:MI') AS stamp,state,reply,
      to_char(responded,'YYYY-MM-DD HH24:MI') AS answer,promised,note,expires>now() AND responded IS NULL
      AND i.open_cents=r.balance AND i.currency=r.currency AND i.due_date=r.due AS active
      FROM ar_reminders r JOIN invoices i USING(tenant_id,invoice_id) WHERE tenant_id=? AND invoice_id=? ORDER BY created DESC LIMIT 100""",t,invoice)(r =>
      ContactEvent(str(r,"id"),str(r,"actor"),str(r,"channel"),str(r,"stamp"),str(r,"state"),str(r,"reply"),
        str(r,"answer"),str(r,"promised"),str(r,"note"),r.getBoolean("active"),r.getInt("tone")))
  }

  def contact(t: String,actor: String,p: APContact) = tx { db =>
    if p.contact.length>80 || p.contact.exists(_.isControl) then invalid("Enter the AP contact name.")
    if p.email.nonEmpty && !validEmail(p.email) then invalid("Enter one email address.")
    if (p.phone.nonEmpty || p.whatsappOk) && !p.phone.matches("[+][1-9][0-9]{7,14}") then invalid("Use an international phone number such as +919876543210.")
    val n = Db.exec(db,"""INSERT INTO ar_contacts(tenant_id,customer_id,contact,email,phone,whatsapp_ok)
      SELECT tenant_id,customer_id,?,?,?,? FROM customers WHERE tenant_id=? AND customer_id=?
      ON CONFLICT(tenant_id,customer_id) DO UPDATE SET contact=excluded.contact,email=excluded.email,
      phone=excluded.phone,whatsapp_ok=excluded.whatsapp_ok""",p.contact.trim,p.email,p.phone,p.whatsappOk,t,p.customer)
    if n!=1 then throw absent
    Db.exec(db,"""UPDATE ar_reminders r SET expires=now() FROM invoices i
      WHERE r.tenant_id=? AND r.tenant_id=i.tenant_id AND r.invoice_id=i.invoice_id AND i.customer_id=?
      AND r.expires>now() AND r.responded IS NULL""",t,p.customer)
    audit(db,t,actor,"contact_updated",p.customer)
    true
  }
  private def validEmail(s: String) = s.length<=254 && s.matches("""[^\s@,;<>]+@[^\s@,;<>]+\.[^\s@,;<>]+""")

  private val source = """ FROM invoices i JOIN customers c USING(tenant_id,customer_id)
    LEFT JOIN ar_contacts a USING(tenant_id,customer_id) """
  def review(t: String,actor: String,p: ReviewReminder) = tx { db =>
    if p.reason.trim.length<5 || p.reason.length>300 then invalid("Record the outcome of the review.")
    val balance = Db.rows(db,"SELECT open_cents FROM invoices WHERE tenant_id=? AND invoice_id=? FOR UPDATE",t,p.invoice)(_.getLong(1)).headOption.getOrElse(throw absent)
    val plan = FollowUpPolicy.current(db,t,p.invoice)
    if !plan.review || plan.count!=p.count || balance!=p.balance then throw conflict
    Db.exec(db,"""INSERT INTO reminder_reviews(tenant_id,invoice_id,balance,contacts,reviewer,reason) VALUES (?,?,?,?,?,?)
      ON CONFLICT(invoice_id) DO UPDATE SET balance=excluded.balance,contacts=excluded.contacts,reviewer=excluded.reviewer,
        reason=excluded.reason,reviewed_at=now()""",t,p.invoice,balance,p.count,actor,p.reason.trim)
    Db.exec(db,"""INSERT INTO audit_log(tenant_id,actor,action,subject,details) VALUES (?,?,'collections.review',?,?::jsonb)""",
      t,actor,p.invoice,ujson.Obj("reason"->p.reason.trim,"contacts"->p.count).render())
    true
  }

  def prepare(t: String,actor: String,p: ReminderRequest) = tx { db =>
    if !Set("email","whatsapp","voice")(p.channel) then invalid("Select a reminder channel.")
    if i2c.agents.Memory.legalHoldForInvoice(t,p.invoice) then throw HttpError(423,"legal_hold","This customer is under a legal hold. Reminders are suppressed.")
    val (amount,currency,due,allowed,email) = Db.rows(db,"""SELECT i.open_cents,i.currency,i.due_date,a.whatsapp_ok,
      coalesce(a.email,c.email,'')""" + source + "WHERE i.tenant_id=? AND i.invoice_id=? FOR UPDATE OF i",t,p.invoice)(
      r => (r.getLong(1),r.getString(2),r.getDate(3).toLocalDate,r.getBoolean(4),r.getString(5))).headOption.getOrElse(throw absent)
    if amount<=0 || amount!=p.balance then throw conflict
    if p.channel!="email" && !allowed then invalid("Confirm WhatsApp permission for this contact first.")
    if p.channel=="email" && !validEmail(email) then invalid("Save an AP email address first.")
    val plan = FollowUpPolicy.current(db,t,p.invoice)
    val tone = if p.level==0 then plan.level else p.level
    FollowUpPolicy.check(plan,tone)
    val id = UUID.randomUUID().toString
    val key = id + UUID.randomUUID().toString
    Db.exec(db,"""INSERT INTO ar_reminders(id,tenant_id,invoice_id,actor,channel,key_hash,balance,currency,due,tone)
      VALUES (?,?,?,?,?,?,?,?,?,?)""",id,t,p.invoice,actor,p.channel,hash(key),amount,currency,due,tone)
    audit(db,t,actor,"prepared_"+p.channel,p.invoice)
    ReminderLink(id,key,publicUrl)
  }

  private val live = """ r.expires>now() AND r.responded IS NULL AND i.open_cents=r.balance
    AND i.currency=r.currency AND i.due_date=r.due """
  private def lookup(db: Connection,auth: Option[String]) =
    val token = auth.filter(_.startsWith("Bearer ")).map(_.drop(7)).getOrElse(throw absent)
    Db.rows(db,"""SELECT r.id,r.tenant_id,t.name,r.invoice_id,r.balance,r.currency,r.due,current_date
      FROM ar_reminders r JOIN invoices i USING(tenant_id,invoice_id) JOIN tenants t USING(tenant_id)
      WHERE r.key_hash=? AND """+live+" FOR UPDATE OF i,r",hash(token))(r =>
        (r.getString(1),r.getString(2),ReplyWindow(r.getString(3),r.getString(4),r.getLong(5),r.getString(6),
          r.getString(7),r.getString(8)))).headOption.getOrElse(throw absent)

  def window(auth: Option[String]) = tx(db => lookup(db,auth)._3)
  def reply(auth: Option[String],p: PaymentReply) = tx { db =>
    val (id,t,w) = lookup(db,auth)
    if !Set("promise","paid","dispute")(p.status) || p.note.length>500 || (p.status!="promise" && p.note.trim.isEmpty) then
      invalid("Choose a response and provide the payment reference or dispute details.")
    val date = if p.status=="promise" then
      Try(LocalDate.parse(p.promised)).toOption.filter(!_.isBefore(LocalDate.parse(w.today))).getOrElse(invalid("Choose today or a future payment date."))
    else null
    Db.exec(db,"UPDATE ar_reminders SET reply=?,promised=?,note=?,responded=clock_timestamp() WHERE id=?",p.status,date,p.note.trim,id)
    Db.exec(db,"UPDATE ar_reminders SET expires=now() WHERE tenant_id=? AND invoice_id=? AND responded IS NULL AND expires>now()",t,w.invoice)
    audit(db,t,"AP link "+id,"reported_"+p.status,w.invoice)
    true
  }

  def action(t: String,actor: String,op: String,p: ReminderAction): Boolean =
    val ref = tx { db =>
      val (invoice,channel,email,tone) = Db.rows(db,"SELECT i.invoice_id,r.channel,coalesce(a.email,c.email,''),r.tone" + source +
        " JOIN ar_reminders r ON r.tenant_id=i.tenant_id AND r.invoice_id=i.invoice_id WHERE r.tenant_id=? AND r.id=? AND "+
        live+" FOR UPDATE OF i,r",t,p.id)(r => (r.getString(1),r.getString(2),r.getString(3),r.getInt(4))).headOption.getOrElse(throw absent)
      if op=="email" && (!enabled || channel!="email" || p.email!=email || !validEmail(email) || p.message.trim.isEmpty || p.message.length>2000) then
        invalid("Verify the email configuration, message and saved contact.")
      if op!="revoke" && i2c.agents.Memory.legalHoldForInvoice(t,invoice) then
        throw HttpError(423,"legal_hold","This customer is under a legal hold. Reminders are suppressed.")
      if op!="revoke" then FollowUpPolicy.check(FollowUpPolicy.current(db,t,invoice),tone)
      val n = op match
        case "revoke" => Db.exec(db,"UPDATE ar_reminders SET expires=now() WHERE id=? AND state<>'sending'",p.id)
        case "confirm" | "email" => Db.exec(db,"UPDATE ar_reminders SET state=?,sent_at=clock_timestamp() WHERE id=? AND actor=? AND state='prepared' AND key_hash=?",
          if op=="email" then "sending" else "confirmed",p.id,actor,hash(p.key))
        case _ => throw absent
      if n!=1 then throw conflict
      audit(db,t,actor,op,invoice)
      invoice
    }
    if op=="email" then
      val state = Try {
        val data = ujson.Obj("from"->from,"to"->ujson.Arr(p.email),"subject"->s"Payment update for invoice $ref",
          "text"->(p.message+"\n\n"+publicUrl+"/reply#"+p.key))
        val req = HttpRequest.newBuilder(URI.create("https://api.resend.com/emails")).timeout(Duration.ofSeconds(15))
          .header("Content-Type","application/json").header("Authorization","Bearer "+secret).header("Idempotency-Key",p.id)
          .POST(HttpRequest.BodyPublishers.ofString(data.render())).build()
        val status = mailClient.send(req,HttpResponse.BodyHandlers.discarding()).statusCode()
        if status/100==2 then "accepted" else if status/100==4 then "rejected" else "unknown"
      }.getOrElse("unknown")
      tx { db =>
        Db.exec(db,"UPDATE ar_reminders SET state=? WHERE id=? AND tenant_id=?",state,p.id,t)
        audit(db,t,actor,"email_"+state,ref)
      }
      if state!="accepted" then throw HttpError(502,"email_"+state,s"Email status $state. Check the provider before retrying.")
    true

  private lazy val mailClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
