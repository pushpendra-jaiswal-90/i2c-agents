package i2c.agents

import java.util.UUID

/** Credit limits: from each customer's risk score, revenue and exposure the agent proposes a new limit with a memo a
  * credit manager can read. The credit manager approves within their raise ceiling; the new limit goes to the ERP
  * (customers.credit_limit_cents here, plus a credit.limit_changed event for the real ERP). */
object Credit:
  val agentId = "credit-risk"
  final case class Proposal(id: String, customer: String, name: String, currency: String, current: Option[Long], proposed: Long, memo: String,
                            drivers: ujson.Value, status: String, decidedBy: Option[String], createdAt: String)

  private def monthsFor(band: String) = band match { case "low" => 3.0; case "medium" => 2.0; case _ => 1.0 }
  private def round(v: Long, ccy: String) = { val step = if ccy == "INR" then 10000000L else 100000L; ((v + step / 2) / step) * step }

  def memoTemplate(name: String, ccy: String, cur: Option[Long], prop: Long, band: String, score: Double, revenue: Long, exposure: Long, reasons: List[String]): String =
    s"""$name: credit risk is $band (score ${f"$score%.2f"}). Revenue over the last 12 months was ${Explain.money(revenue, ccy)} and current exposure is ${Explain.money(exposure, ccy)}.
       |The limit moves from ${cur.map(Explain.money(_, ccy)).getOrElse("none")} to ${Explain.money(prop, ccy)}, about ${monthsFor(band).toInt} month(s) of purchases.
       |${if reasons.nonEmpty then "Drivers: " + reasons.take(4).mkString("; ") + "." else ""}""".stripMargin.trim

  /** Every amount in a memo must be one of the figures it was given. */
  def memoGrounded(text: String, figures: Set[Long]): Boolean = Extraction.amountsIn(text).subsetOf(figures)

  def propose(tenant: String): Int =
    Platform.migrate()
    val policy = Policy.get(tenant)
    if Policy.killed(policy, "credit") then { println("credit is switched off for this tenant"); return 0 }
    val rows = Db.use(db => Db.rows(db,
      """SELECT r.customer_id, c.name, r.currency, c.credit_limit_cents, r.credit_band, r.credit_score, r.revenue_12m_cents, r.exposure_cents, r.result::text
         FROM risk_scores r JOIN customers c USING (customer_id) WHERE r.tenant_id=?
         AND NOT EXISTS (SELECT 1 FROM credit_actions a WHERE a.tenant_id=r.tenant_id AND a.customer_id=r.customer_id AND a.status='proposed')""", tenant)(r =>
      (r.getString(1), r.getString(2), r.getString(3), Option(r.getObject(4)).map(_ => r.getLong(4)), r.getString(5), r.getDouble(6), r.getLong(7), r.getLong(8), ujson.read(r.getString(9)))))
    var n = 0
    for (cust, name, ccy, cur, band0, score, revenue, exposure, result0) <- rows do
      // the bureau's view can only make the band worse: a low score or a recent default caps the limit
      val bureau = Connectors.Bureau.latest(tenant, cust)
      val band = bureau match
        case Some((_, s, _, d, _)) if d > 0 || s < 550 => "high"
        case Some((_, s, _, _, _)) if s < 650 && band0 == "low" => "medium"
        case _ => band0
      val result = bureau.fold(result0) { (b, s, rating, d, date) =>
        val r = ujson.copy(result0)
        val reasons = r.obj.get("reasons").map(_.arr.toList).getOrElse(Nil) :+ ujson.Str(s"$b score $s${rating.map(x => s" ($x)").getOrElse("")}, $d default(s) in 12 months, report of $date")
        r("reasons") = ujson.Arr.from(reasons); r }
      val target = round(math.max((revenue / 12.0 * monthsFor(band)).toLong, exposure), ccy)
      val change = cur.map(c => math.abs(target - c).toDouble / c.max(1)).getOrElse(1.0)
      if target > 0 && change >= 0.2 then
        val reasons = result.obj.get("reasons").orElse(result.obj.get("credit_reasons")).map(_.arr.toList.map(v => v.strOpt.getOrElse(v.render()))).getOrElse(Nil)
        val fallback = memoTemplate(name, ccy, cur, target, band, score, revenue, exposure, reasons)
        val facts = ujson.Obj("customer" -> name, "currency" -> ccy, "current_limit" -> cur.map(c => ujson.Str(Explain.money(c, ccy))).getOrElse(ujson.Null),
          "proposed_limit" -> Explain.money(target, ccy), "risk_band" -> band, "score" -> score, "revenue_12m" -> Explain.money(revenue, ccy),
          "exposure" -> Explain.money(exposure, ccy), "drivers" -> ujson.Arr.from(reasons.take(6).map(ujson.Str(_))))
        val res = ModelGateway.complete(tenant, "credit_memo",
          "Write a four-sentence credit memo for a credit manager: the recommendation, the risk band, revenue and exposure, and the main drivers. Use only the figures given, written exactly as given.",
          facts.render(), fallback)
        val memo = if memoGrounded(res.text, Set(target, revenue, exposure) ++ cur) then res.text else fallback
        val id = s"CL-${UUID.randomUUID().toString.take(8)}"
        Db.use(db => Db.exec(db, "INSERT INTO credit_actions(id, tenant_id, customer_id, current_limit_cents, proposed_limit_cents, currency, memo, drivers) VALUES (?,?,?,?,?,?,?,?::jsonb)",
          id, tenant, cust, cur, target, ccy, memo, ujson.Obj("band" -> band, "score" -> score, "revenue_12m_cents" -> revenue, "exposure_cents" -> exposure,
            "reasons" -> ujson.Arr.from(reasons.map(ujson.Str(_)))).render()))
        Audit.log(tenant, s"agent:$agentId", "credit.limit_proposed", cust, ujson.Obj("id" -> id, "band" -> band), cur.map(ujson.Num(_)), Some(ujson.Num(target.toDouble)))
        n += 1
    println(s"credit [$tenant]: $n limit change(s) proposed")
    n

  def list(tenant: String, status: Option[String]): List[Proposal] =
    Platform.migrate()
    Db.use(db => Db.rows(db,
      """SELECT a.id, a.customer_id, c.name, a.currency, a.current_limit_cents, a.proposed_limit_cents, a.memo, a.drivers::text, a.status, a.decided_by, to_char(a.created_at,'YYYY-MM-DD')
         FROM credit_actions a JOIN customers c USING (customer_id) WHERE a.tenant_id=? AND (?::text IS NULL OR a.status=?) ORDER BY a.created_at DESC LIMIT 500""", tenant, status, status)(r =>
      Proposal(r.getString(1), r.getString(2), r.getString(3), r.getString(4), Option(r.getObject(5)).map(_ => r.getLong(5)), r.getLong(6), r.getString(7),
        ujson.read(r.getString(8)), r.getString(9), Option(r.getString(10)), r.getString(11))))

  def decide(tenant: String, id: String, by: String, approve: Boolean, limitOverride: Option[Long], raiseCeiling: Option[Long]): Proposal =
    val p = list(tenant, None).find(_.id == id).getOrElse(throw ToolError("not_found", s"no credit proposal $id"))
    if p.status != "proposed" then throw ToolError("already_decided", s"$id is ${p.status}")
    val limit = limitOverride.getOrElse(p.proposed)
    if limit < 0 then throw ToolError("invalid_amount", "a limit cannot be negative")
    val raise = limit - p.current.getOrElse(0L)
    if approve then raiseCeiling.filter(raise > _).foreach(c => throw ToolError("above_ceiling", s"raising by ${Explain.money(raise, p.currency)} is above your limit of ${Explain.money(c, p.currency)}"))
    Db.use { db =>
      Db.exec(db, "UPDATE credit_actions SET status=?, decided_by=?, decided_at=now(), proposed_limit_cents=? WHERE id=?", if approve then "approved" else "rejected", by, limit, id)
      if approve then
        Db.exec(db, "UPDATE customers SET credit_limit_cents=? WHERE tenant_id=? AND customer_id=?", limit, tenant, p.customer)
        Outbox.emitIn(db, tenant, "credit.limit_changed", p.customer, ujson.Obj("customer_id" -> p.customer, "currency" -> p.currency, "limit_cents" -> limit,
          "previous_cents" -> p.current.map(ujson.Num(_)).getOrElse(ujson.Null)), Some(s"credit:$tenant:$id"))
    }
    Audit.log(tenant, by, if approve then "credit.limit_approved" else "credit.limit_rejected", p.customer, ujson.Obj("id" -> id),
      p.current.map(ujson.Num(_)), Some(ujson.Num(limit.toDouble)))
    list(tenant, None).find(_.id == id).get
