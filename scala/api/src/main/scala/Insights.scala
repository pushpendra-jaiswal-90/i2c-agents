package i2c.server

import i2c.agents.{Db, Risk => RiskAgent}
import i2c.api.*
import java.sql.ResultSet
import java.time.LocalDate

/** Read side for the "needs attention" dashboard and the customers (churn and credit) pages, plus the credit actions.
  * Reads are SQL filtered by tenant. Scoring, order decisions and overrides run the credit-risk agent, so they go through
  * the gateway like every other change. */
object Insights:
  import Api.HttpError

  private def rows[T](sql: String, params: Any*)(f: ResultSet => T): List[T] = Db.use(c => Db.rows(c, sql, params*)(f))
  private def opt(r: ResultSet, i: Int): Option[String] = Option(r.getString(i))
  private def optL(r: ResultSet, i: Int): Option[Long] = Option(r.getObject(i)).map(_.asInstanceOf[Number].longValue)
  private def optD(v: ujson.Value): Option[Double] = v match { case ujson.Num(n) => Some(n); case _ => None }
  private def optLong(v: ujson.Value): Option[Long] = v match { case ujson.Num(n) => Some(n.toLong); case ujson.Str(s) => s.toLongOption; case _ => None }

  // ---------- needs attention ----------
  private val perKind = 40

  def attention(t: String): Attention =
    val tenant = Api.tenant(t)
    val today = LocalDate.now()
    val items = List.newBuilder[AttentionItem]
    val groups = List.newBuilder[AttentionGroup]
    def group(kind: String, label: String, severity: String, link: String, found: List[AttentionItem], count: Option[Int] = None,
              totals: Option[List[Amount]] = None): Unit =
      val n = count.getOrElse(found.size)
      if n > 0 then
        val amounts = totals.getOrElse(found.filter(_.currency.isDefined).groupMapReduce(_.currency.get)(_.amountCents)(_ + _).toList.sorted.map(Amount.apply))
        groups += AttentionGroup(kind, label, severity, n, amounts, link)
        items ++= found.take(perKind)

    // receipts
    val awaiting = rows("""SELECT case_id, payment_ref, currency, amount_cents, coalesce(customer_id, ''), (current_date - updated_at::date)
                           FROM cases WHERE tenant_id=? AND status='awaiting_approval' ORDER BY amount_cents DESC""", t)(r =>
      AttentionItem("receipt_approval", "critical", s"Approve receipt ${r.getString(2)}", s"over the approval limit; customer ${r.getString(5)}",
        Some(r.getString(3)), r.getLong(4), Some(r.getInt(6)), s"receipts?case=${r.getString(1)}"))
    group("receipt_approval", "Receipts awaiting approval", "critical", "receipts?status=awaiting_approval", awaiting)
    val review = rows("""SELECT case_id, payment_ref, currency, amount_cents, coalesce(exception_type, ''), (current_date - updated_at::date)
                         FROM cases WHERE tenant_id=? AND status='needs_review' ORDER BY amount_cents DESC""", t)(r =>
      AttentionItem("receipt_review", "high", s"Review receipt ${r.getString(2)}", Labels.exception.getOrElse(r.getString(5), r.getString(5)),
        Some(r.getString(3)), r.getLong(4), Some(r.getInt(6)), s"receipts?case=${r.getString(1)}"))
    group("receipt_review", "Receipts needing review (unapplied cash)", "high", "receipts?status=needs_review", review)

    // payables
    val runs = rows("""SELECT r.run_id, r.currency_mix, r.total_cents, EXISTS (SELECT 1 FROM approvals a WHERE a.subject = r.run_id), (current_date - r.created_at::date)
                       FROM payment_runs r WHERE r.tenant_id=? AND r.status='draft' ORDER BY r.total_cents DESC""", t)(r =>
      if r.getBoolean(4) then AttentionItem("run_release", "high", s"Release payment run ${r.getString(1)}", "approved, not sent to the bank yet",
        Some(r.getString(2)), r.getLong(3), Some(r.getInt(5)), "payables")
      else AttentionItem("run_approval", "critical", s"Approve payment run ${r.getString(1)}", "needs a named approver before release",
        Some(r.getString(2)), r.getLong(3), Some(r.getInt(5)), "payables"))
    group("run_approval", "Payment runs awaiting approval", "critical", "payables", runs.filter(_.kind == "run_approval"))
    group("run_release", "Approved runs not released", "high", "payables", runs.filter(_.kind == "run_release"))
    val rejected = rows("""SELECT p.payment_id, v.name, p.currency, p.amount_cents, coalesce(p.reason_text, p.reason_code, '')
                           FROM payments p JOIN vendors v USING (vendor_id) WHERE p.tenant_id=? AND p.status='rejected' ORDER BY p.amount_cents DESC""", t)(r =>
      AttentionItem("payment_rejected", "critical", s"Payment to ${r.getString(2)} rejected", s"${r.getString(1)}: ${r.getString(5)}",
        Some(r.getString(3)), r.getLong(4), None, "payables"))
    group("payment_rejected", "Payments rejected by the bank", "critical", "payables", rejected)
    val unverified = rows("""SELECT v.vendor_id, v.name, b.currency, sum(b.open_cents), min(b.due_date) - current_date
                             FROM bills b JOIN vendors v USING (vendor_id)
                             WHERE b.tenant_id=? AND NOT v.bank_verified AND b.open_cents > 0 AND b.status <> 'paid' AND b.due_date <= current_date + 7
                             GROUP BY 1, 2, 3 ORDER BY 4 DESC""", t)(r =>
      AttentionItem("vendor_unverified", "high", s"Verify bank details of ${r.getString(2)}", s"bills due in ${r.getInt(5).max(0)} days cannot be paid until the call-back is done",
        Some(r.getString(3)), r.getLong(4), None, "payables"))
    group("vendor_unverified", "Vendors with bills due and unverified bank details", "high", "payables", unverified)
    // TDS deducted from vendors is due to the government by the 7th of the next month (Indian tenants)
    val due = today.withDayOfMonth(1).plusMonths(1).withDayOfMonth(7)
    val tds = rows("""SELECT x.section, b.currency, sum(x.amount_cents), count(*) FROM tds_payable x JOIN bills b USING (bill_id)
                      WHERE x.tenant_id=? AND x.status='to_deposit' GROUP BY 1, 2 ORDER BY 3 DESC""", t)(r =>
      val days = java.time.temporal.ChronoUnit.DAYS.between(today, due).toInt
      AttentionItem("tds_due", if days <= 5 then "critical" else "medium", s"Deposit TDS under section ${r.getString(1)}",
        s"${r.getInt(4)} deduction(s); due by $due ($days days)", Some(r.getString(2)), r.getLong(3), None, "payables"))
    group("tds_due", s"TDS to deposit by $due", if tds.exists(_.severity == "critical") then "critical" else "medium", "payables", tds)

    // credit: orders
    val orderItems = rows("""SELECT o.order_id, c.name, o.currency, o.amount_cents, o.status, o.decision->>'credit_band', (current_date - o.order_date), o.customer_id,
                                    o.decision->'conditions'->>0
                             FROM orders o JOIN customers c USING (customer_id)
                             WHERE o.tenant_id=? AND o.status IN ('held', 'prepay_requested', 'pending_credit') ORDER BY o.amount_cents DESC""", t)(r =>
      val (kind, sev, title) = r.getString(5) match
        case "held" if opt(r, 6).contains("low") => ("order_limit", "high", s"Raise credit limit for ${r.getString(2)}?")
        case "held" => ("order_held", "high", s"Order ${r.getString(1)} on credit hold")
        case "prepay_requested" => ("order_prepay", "medium", s"Prepayment asked from ${r.getString(2)}")
        case _ => ("order_pending", "medium", s"Order ${r.getString(1)} waiting for a credit decision")
      AttentionItem(kind, sev, title, opt(r, 9).getOrElse(r.getString(2)), Some(r.getString(3)), r.getLong(4), Some(r.getInt(7)),
        s"customers/${r.getString(8)}"))
    group("order_limit", "Held orders from customers who pay on time (limit too low)", "high", "orders?status=held", orderItems.filter(_.kind == "order_limit"))
    group("order_held", "Orders on credit hold", "high", "orders?status=held", orderItems.filter(_.kind == "order_held"))
    group("order_prepay", "Orders waiting for prepayment", "medium", "orders?status=prepay_requested", orderItems.filter(_.kind == "order_prepay"))
    group("order_pending", "Orders not yet credit-checked", "medium", "orders?status=pending_credit", orderItems.filter(_.kind == "order_pending"))

    // receivables
    val overdue = rows("""SELECT i.customer_id, c.name, i.currency, sum(i.open_cents), max(current_date - i.due_date), count(*)
                          FROM invoices i JOIN customers c USING (customer_id)
                          WHERE i.tenant_id=? AND i.open_cents > 0 AND i.due_date < current_date - 60
                          GROUP BY 1, 2, 3 ORDER BY 4 DESC""", t)(r =>
      val days = r.getInt(5)
      AttentionItem("overdue_60", if days > 90 then "critical" else "high", s"Collect from ${r.getString(2)}",
        s"${r.getInt(6)} invoice(s) over 60 days past due, oldest $days days", Some(r.getString(3)), r.getLong(4), Some(days), s"customers/${r.getString(1)}"))
    group("overdue_60", "Customers with invoices 60+ days overdue", if overdue.exists(_.severity == "critical") then "critical" else "high",
      "customers?sort=exposure", overdue)
    val deds = rows("""SELECT i.customer_id, c.name, i.currency, sum(d.amount_cents), max(current_date - d.created_at::date), count(*)
                       FROM deductions d JOIN invoices i USING (invoice_id) JOIN customers c ON c.customer_id = i.customer_id
                       WHERE d.tenant_id=? AND d.status='open' AND d.created_at < now() - interval '30 days'
                       GROUP BY 1, 2, 3 ORDER BY 4 DESC""", t)(r =>
      AttentionItem("deduction_aging", "medium", s"Resolve deductions taken by ${r.getString(2)}", s"${r.getInt(6)} open over 30 days, oldest ${r.getInt(5)} days",
        Some(r.getString(3)), r.getLong(4), Some(r.getInt(5)), s"customers/${r.getString(1)}"))
    group("deduction_aging", "Deductions open over 30 days", "medium", "customers", deds)

    // churn
    val churn = rows("""SELECT r.customer_id, c.name, r.currency, r.revenue_12m_cents, r.churn_score, r.result->'churn_signals'->0->>'detail'
                        FROM risk_scores r JOIN customers c USING (customer_id)
                        WHERE r.tenant_id=? AND r.churn_band='high' ORDER BY r.revenue_12m_cents DESC""", t)(r =>
      AttentionItem("churn_risk", "high", s"${r.getString(2)} may be drifting away", opt(r, 6).getOrElse("churn risk high"),
        Some(r.getString(3)), r.getLong(4), None, s"customers/${r.getString(1)}"))
    group("churn_risk", "Customers at high churn risk (12-month revenue)", "high", "customers?churn=high", churn)

    val inboxFiles = Api.bankFiles(t)
    if inboxFiles.nonEmpty then
      group("bank_files", "Bank files waiting to be processed", "medium", "bank",
        List(AttentionItem("bank_files", "medium", s"${inboxFiles.size} bank file(s) in the inbox", inboxFiles.map(_.name).take(3).mkString(", "), None, 0L, None, "bank")),
        count = Some(inboxFiles.size), totals = Some(Nil))

    val sev = Map("critical" -> 0, "high" -> 1, "medium" -> 2)
    val scoredAt = rows("SELECT max(as_of)::text FROM risk_scores WHERE tenant_id=?", t)(opt(_, 1)).headOption.flatten
    Attention(tenant, today.toString, groups.result().sortBy(g => (sev(g.severity), -g.count)),
      items.result().sortBy(i => (sev(i.severity), -i.amountCents)), scoredAt)

  // ---------- customers ----------
  private val customerCols =
    """c.customer_id, c.name, c.segment, c.city, coalesce(r.currency, t.base_currency), r.churn_score, r.churn_band, r.credit_score, r.credit_band,
       coalesce(r.revenue_12m_cents, 0), coalesce(r.exposure_cents, (SELECT coalesce(sum(open_cents), 0) FROM invoices i WHERE i.customer_id = c.customer_id)),
       c.credit_limit_cents,
       coalesce(r.result->'churn_signals'->0->>'detail', r.result->'credit_signals'->0->>'detail'),
       (SELECT count(*) FROM orders o WHERE o.customer_id = c.customer_id AND o.status IN ('pending_credit', 'held', 'prepay_requested'))"""
  private def customerRow(r: ResultSet) = CustomerRow(r.getString(1), r.getString(2), opt(r, 3), r.getString(4), r.getString(5),
    Option(r.getObject(6)).map(_ => r.getDouble(6)), opt(r, 7), Option(r.getObject(8)).map(_ => r.getDouble(8)), opt(r, 9),
    r.getLong(10), r.getLong(11), optL(r, 12), opt(r, 13), r.getInt(14))

  /** One page of customers. `sort` is churn | credit | revenue | exposure | name; `churn` and `credit` filter by band;
    * `q` matches id, name or city. */
  def customers(t: String, q: Map[String, String]): CustomerPage =
    val where = List.newBuilder[String]
    val params = List.newBuilder[Any]
    params += t
    q.get("churn").filter(Set("low", "medium", "high")).foreach { b => where += "r.churn_band = ?"; params += b }
    q.get("credit").filter(Set("low", "medium", "high")).foreach { b => where += "r.credit_band = ?"; params += b }
    q.get("q").map(_.trim).filter(_.nonEmpty).foreach { s =>
      where += "(c.customer_id ILIKE ? OR c.name ILIKE ? OR c.city ILIKE ?)"; val p = s"%${s.replace("%", "")}%"; params += p; params += p; params += p
    }
    val order = q.getOrElse("sort", "churn") match
      case "credit" => "r.credit_score DESC NULLS LAST, c.customer_id"
      case "revenue" => "coalesce(r.revenue_12m_cents, 0) DESC, c.customer_id"
      case "exposure" => "coalesce(r.exposure_cents, 0) DESC, c.customer_id"
      case "name" => "c.name, c.customer_id"
      case _ => "r.churn_score * greatest(r.revenue_12m_cents, 1) DESC NULLS LAST, c.customer_id" // revenue at risk
    val limit = q.get("limit").flatMap(_.toIntOption).filter(n => n > 0 && n <= 500).getOrElse(100)
    val offset = q.get("offset").flatMap(_.toIntOption).filter(_ >= 0).getOrElse(0)
    val w = where.result()
    val filter = if w.isEmpty then "" else w.mkString(" AND ", " AND ", "")
    val from = s"FROM customers c JOIN tenants t USING (tenant_id) LEFT JOIN risk_scores r ON r.tenant_id = c.tenant_id AND r.customer_id = c.customer_id WHERE c.tenant_id = ?$filter"
    val ps = params.result()
    val total = rows(s"SELECT count(*) $from", ps*)(_.getInt(1)).head
    val page = rows(s"SELECT $customerCols $from ORDER BY $order LIMIT $limit OFFSET $offset", ps*)(customerRow)
    def bands(col: String) = rows(s"SELECT $col, count(*) FROM risk_scores WHERE tenant_id=? GROUP BY 1 ORDER BY 1", t)(r => StatusCount(r.getString(1), r.getInt(2)))
      .sortBy(b => Risk.bandRank(b.status))
    CustomerPage(page, total, bands("churn_band"), bands("credit_band"),
      rows("SELECT currency, sum(revenue_12m_cents) FROM risk_scores WHERE tenant_id=? AND churn_band='high' GROUP BY 1", t)(r => Amount(r.getString(1), r.getLong(2))),
      rows("SELECT max(as_of)::text FROM risk_scores WHERE tenant_id=?", t)(opt(_, 1)).headOption.flatten)

  private def decisionOf(v: ujson.Value): Option[OrderDecision] = v match
    case o: ujson.Obj if o.value.contains("decision") =>
      Some(OrderDecision(o("decision").str, optLong(o("order_cents")).getOrElse(0L), optLong(o("exposure_after_cents")).getOrElse(0L),
        o.value.get("credit_limit_cents").flatMap(optLong), o.value.get("headroom_cents").flatMap(optLong),
        o.value.get("credit_score").flatMap(optD).getOrElse(0.0), o.value.get("credit_band").map(_.str).getOrElse(""),
        o.value.get("reasons").map(_.arr.map(_.str).toList).getOrElse(Nil), o.value.get("conditions").map(_.arr.map(_.str).toList).getOrElse(Nil)))
    case _ => None

  private val orderCols = """o.order_id, o.customer_id, c.name, o.order_date::text, o.currency, o.amount_cents, o.status, o.decision::text, o.decided_by,
                             to_char(o.decided_at, 'YYYY-MM-DD HH24:MI')"""
  private def orderRow(r: ResultSet) = OrderRow(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.getLong(6),
    r.getString(7), opt(r, 8).flatMap(s => decisionOf(ujson.read(s))), opt(r, 9), opt(r, 10))

  def orders(t: String, q: Map[String, String]): List[OrderRow] =
    val status = q.get("status").filter(_.matches("[a-z_]{3,30}"))
    val limit = q.get("limit").flatMap(_.toIntOption).filter(n => n > 0 && n <= 1000).getOrElse(300)
    rows(s"""SELECT $orderCols FROM orders o JOIN customers c USING (customer_id)
             WHERE o.tenant_id=? AND o.status <> 'invoiced' ${if status.isDefined then "AND o.status = ?" else ""}
             ORDER BY CASE o.status WHEN 'held' THEN 0 WHEN 'pending_credit' THEN 1 WHEN 'prepay_requested' THEN 2 ELSE 3 END, o.amount_cents DESC
             LIMIT $limit""", (Seq(t) ++ status.toSeq)*)(orderRow)

  def customer(t: String, id: String): CustomerDetail =
    val row = rows(s"SELECT $customerCols FROM customers c JOIN tenants t USING (tenant_id) LEFT JOIN risk_scores r ON r.tenant_id = c.tenant_id AND r.customer_id = c.customer_id WHERE c.tenant_id=? AND c.customer_id=?", t, id)(customerRow)
      .headOption.getOrElse(throw HttpError(404, "unknown_customer", s"no customer $id for $t"))
    // features come live from the ERP (through the gateway), so the page is current even before the next scoring run
    val f = RiskAgent.features(i2c.agents.Mcp(RiskAgent.agentId, "ui", t), t, LocalDate.now(), Some(id)).headOption.getOrElse(ujson.Obj())
    val stored = rows("SELECT result::text FROM risk_scores WHERE tenant_id=? AND customer_id=?", t, id)(r => ujson.read(r.getString(1))).headOption
    def sigs(k: String) = stored.flatMap(_.obj.get(k)).map(_.arr.toList).getOrElse(Nil).map(s => Signal(s("code").str, s("detail").str, s("weight").num))
    def fl(k: String) = f.obj.get(k).flatMap(optLong).getOrElse(0L)
    val invoices = rows("""SELECT i.invoice_id, i.customer_id, c.name, i.currency, i.amount_cents, i.open_cents, i.invoice_date::text, i.due_date::text,
                                  EXISTS (SELECT 1 FROM invoice_lines l WHERE l.invoice_id = i.invoice_id)
                           FROM invoices i JOIN customers c USING (customer_id) WHERE i.tenant_id=? AND i.customer_id=? AND i.open_cents > 0
                           ORDER BY i.due_date LIMIT 50""", t, id)(r =>
      InvoiceRow(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getLong(5), r.getLong(6), r.getString(7), r.getString(8), r.getBoolean(9)))
    CustomerDetail(row, sigs("churn_signals"), sigs("credit_signals"),
      stored.flatMap(_.obj.get("actions")).map(_.arr.map(_.str).toList).getOrElse(Nil),
      f.obj.get("monthly_orders_cents").map(_.arr.toList.flatMap(optLong)).getOrElse(Nil),
      f.obj.get("days_since_last_order").flatMap(optLong), f.obj.get("median_order_gap_days").flatMap(optD),
      f.obj.get("avg_days_to_pay_recent").flatMap(optD), f.obj.get("avg_days_to_pay_prior").flatMap(optD),
      fl("open_cents"), fl("overdue_cents"), fl("overdue_60_cents"),
      rows(s"SELECT $orderCols FROM orders o JOIN customers c USING (customer_id) WHERE o.tenant_id=? AND o.customer_id=? ORDER BY o.order_date DESC LIMIT 20", t, id)(orderRow),
      invoices)

  def checkOrder(t: String, req: CheckOrderRequest): OrderDecision =
    if req.amountCents <= 0 then throw HttpError(400, "bad_amount", "the order amount must be more than zero")
    customer(t, req.customerId) // 404 for an unknown customer
    decisionOf(RiskAgent.whatIf(t, req.customerId, req.amountCents, LocalDate.now())).getOrElse(throw HttpError(502, "no_decision", "the scoring server gave no decision"))

  def overrideOrder(t: String, orderId: String, req: OrderOverride): ActionResult =
    if !Rules.validApprover(req.person) then throw HttpError(400, "person_required", "say who is making this decision")
    if !Risk.overrideTo.contains(req.status) then throw HttpError(400, "bad_status", s"one of ${Risk.overrideTo.mkString(", ")}")
    if rows("SELECT 1 FROM orders WHERE tenant_id=? AND order_id=?", t, orderId)(_.getInt(1)).isEmpty then throw HttpError(404, "unknown_order", s"no order $orderId for $t")
    Api.action(t)(RiskAgent.override_(t, orderId, req.status, req.person.trim))
