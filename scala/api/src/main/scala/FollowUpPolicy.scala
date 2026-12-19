package i2c.server

import i2c.api.ReminderPlan
import i2c.agents.Db
import java.sql.Connection

object FollowUpPolicy:
  val empty = ReminderPlan(0,1,"email","",false,"",false,0)
  final case class Facts(count: Int, late: Int, status: String, broken: Int, partial: Boolean,
                         punctual: Boolean, recent: Boolean, reviewed: Boolean, uncertain: Boolean)

  def decide(f: Facts): ReminderPlan =
    val cap = if f.late < 0 then 1 else if f.late < 3 then 2 else if f.late < 7 then 3 else if f.late < 15 then 4 else 5
    val goodwill = if f.punctual && f.broken == 0 then 1 else 0
    val level = if f.partial then 1 else (1 + f.count - goodwill + (if f.status=="missed" then 1 else 0)).max(1).min(cap)
    val reason =
      if f.partial then "Partial payment received. Acknowledge the revised balance."
      else if f.broken>=2 then "Multiple missed commitments. Review credit before the next order."
      else if f.status=="missed" then "The promised date passed. Ask for a revised date."
      else if goodwill>0 then "Consistent on-time history. Escalation slowed."
      else "Based on completed follow-ups and days overdue."
    val hold =
      if f.status=="settled" then "Invoice settled."
      else if f.status=="promise" then "Wait through the promised payment date."
      else if f.uncertain then "Check the email provider before another reminder."
      else if f.recent then "Wait 24 hours after the last contact."
      else ""
    val review =
      if f.status=="dispute" then "Resolve the dispute before resuming."
      else if f.status=="paid" then "Check the reported transfer before resuming."
      else if f.late>=45 then "Formal recovery review required."
      else if f.late>=30 || f.count>=5 || f.broken>=2 then "Review required before further outreach."
      else ""
    val needsReview = hold.isEmpty && review.nonEmpty && !f.reviewed
    ReminderPlan(f.count,level,if level==2 || level==4 then "voice" else if level==5 then "email" else "whatsapp",
      if needsReview then review else hold,needsReview,reason,f.partial,f.broken)

  // Same facts for the visible page and the locked invoice at prepare/send time.
  def plans(db: Connection,t: String,ids: List[String]): Map[String,ReminderPlan] =
    if ids.isEmpty then return Map.empty
    val placeholders = ids.map(_ => "?").mkString(",")
    Db.rows(db,s"""SELECT i.invoice_id,current_date-i.due_date, i.open_cents,
      h.n, h.broken, h.answer, h.promised, h.balance>i.open_cents AS partial,
      h.last_at>now()-interval '24 hours', h.uncertain,
      v.contacts=h.n AND v.balance=i.open_cents AND v.reviewed_at>now()-interval '24 hours'
        AND v.reviewed_at>=coalesce(h.last_at,'-infinity') AS reviewed,
      (SELECT count(*)>=3 AND bool_and(paid_at<=due_date) FROM invoices past
       WHERE past.tenant_id=i.tenant_id AND past.customer_id=i.customer_id
       AND past.open_cents=0 AND past.paid_at BETWEEN current_date-89 AND current_date) AS punctual,h.promised<current_date AS past_promise
      FROM invoices i LEFT JOIN reminder_reviews v USING(tenant_id,invoice_id)
      CROSS JOIN LATERAL (
        SELECT count(*) FILTER(WHERE completed) AS n,
          count(*) FILTER(WHERE reply='promise' AND promised<current_date AND NOT EXISTS (
            SELECT 1 FROM ar_reminders later WHERE later.tenant_id=a.tenant_id AND later.invoice_id=a.invoice_id
            AND later.responded>a.responded AND later.responded::date<=a.promised)) AS broken,
          (array_agg(reply ORDER BY responded DESC) FILTER(WHERE responded IS NOT NULL))[1] AS answer,
          (array_agg(promised ORDER BY responded DESC) FILTER(WHERE responded IS NOT NULL))[1] AS promised,
          (array_agg(balance ORDER BY at_time DESC) FILTER(WHERE completed))[1] AS balance,
          max(at_time) FILTER(WHERE completed) AS last_at,
          bool_or(state IN ('sending','unknown') AND responded IS NULL AND expires>now()) AS uncertain
        FROM (SELECT *,state IN ('confirmed','accepted') OR responded IS NOT NULL AS completed,
          greatest(coalesce(sent_at,created),responded) AS at_time FROM ar_reminders
          WHERE tenant_id=i.tenant_id AND invoice_id=i.invoice_id) a
      ) h WHERE i.tenant_id=? AND i.invoice_id IN ($placeholders)""",(t :: ids)*) { r =>
      val status = if r.getLong(3)==0 then "settled"
        else if r.getString(6)=="promise" && r.getBoolean("past_promise") then "missed"
        else Option(r.getString(6)).getOrElse("")
      r.getString(1) -> decide(Facts(r.getInt(4),r.getInt(2),status,r.getInt(5),r.getBoolean(8),
        r.getBoolean(12),r.getBoolean(9),r.getBoolean(11),r.getBoolean(10)))
    }.toMap

  def current(db: Connection,t: String,id: String): ReminderPlan =
    plans(db,t,List(id)).getOrElse(id,throw Api.HttpError(404,"not_found","Invoice unavailable."))

  def check(p: ReminderPlan, level: Int): Unit =
    if p.pause.nonEmpty then throw Api.HttpError(409,"paused",p.pause)
    if level<1 || level>p.level then throw Api.HttpError(409,"tone_changed","Refresh the suggested tone before continuing.")
