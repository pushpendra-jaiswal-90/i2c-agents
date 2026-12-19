package i2c.agents

/** Invoice quality: pre-bill checks against the order, the customer's terms, earlier prices, tax arithmetic and
  * duplicates, plus an advisory dispute-risk score. An invoice with defects is blocked from release unless a billing
  * specialist writes an override reason. */
object InvoiceQuality:
  final case class Defect(code: String, detail: String):
    def json: ujson.Obj = ujson.Obj("code" -> code, "detail" -> detail)
  final case class Check(invoiceId: String, customer: String, currency: String, amount: Long, status: String, defects: List[Defect], disputeRisk: Double,
                         overrideReason: Option[String], releasedBy: Option[String])

  private def q[T](sql: String, ps: Any*)(f: java.sql.ResultSet => T): List[T] = Db.use(db => Db.rows(db, sql, ps*)(f))

  def defects(tenant: String, invoiceId: String): (List[Defect], Double) =
    val inv = q("""SELECT i.customer_id, i.currency, i.amount_cents, i.taxable_cents, i.invoice_date, i.due_date, i.order_id, c.gstin, c.segment, c.country, t.country
                   FROM invoices i JOIN customers c USING (customer_id) JOIN tenants t ON t.tenant_id = i.tenant_id WHERE i.tenant_id=? AND i.invoice_id=?""", tenant, invoiceId)(r =>
      (r.getString(1), r.getString(2), r.getLong(3), r.getLong(4), r.getObject(5, classOf[java.time.LocalDate]), r.getObject(6, classOf[java.time.LocalDate]),
        Option(r.getString(7)), Option(r.getString(8)), Option(r.getString(9)), r.getString(10), r.getString(11))).headOption
      .getOrElse(throw ToolError("not_found", s"no invoice $invoiceId"))
    val (cust, ccy, amount, taxable, date, due, orderId, gstin, segment, custCountry, tenantCountry) = inv
    val out = List.newBuilder[Defect]

    // 1. order (purchase order)
    orderId match
      case Some(o) =>
        q("SELECT customer_id, currency, amount_cents FROM orders WHERE tenant_id=? AND order_id=?", tenant, o)(r => (r.getString(1), r.getString(2), r.getLong(3))).headOption match
          case None => out += Defect("order_missing", s"order $o is not in the ledger")
          case Some((oc, _, _)) if oc != cust => out += Defect("order_customer", s"order $o belongs to $oc")
          case Some((_, occ, _)) if occ != ccy => out += Defect("order_currency", s"order $o is in $occ")
          case Some((_, _, oa)) if amount > oa + oa / 100 => out += Defect("over_order", s"invoice is ${Explain.money(amount - oa, ccy)} above order $o")
          case _ => ()
      case None if segment.contains("modern_trade") => out += Defect("po_required", "this customer pays only against a purchase order")
      case None => ()

    // 2. terms: the customer's usual days between invoice and due date
    val usual = q("""SELECT due_date - invoice_date AS d, count(*) FROM invoices WHERE tenant_id=? AND customer_id=? AND invoice_id <> ?
                     GROUP BY 1 ORDER BY 2 DESC LIMIT 1""", tenant, cust, invoiceId)(r => r.getInt(1)).headOption
    val days = java.time.temporal.ChronoUnit.DAYS.between(date, due).toInt
    usual.filter(u => u != days).foreach(u => out += Defect("terms", s"due in $days days; this customer's invoices are usually due in $u"))
    if due.isBefore(date) then out += Defect("due_before_invoice", "the due date is before the invoice date")

    // 3. prices against this customer's earlier invoices
    val lines = q("SELECT description, unit_price_cents, tax_rate_bps, quantity, discount_cents FROM invoice_lines WHERE invoice_id=? ORDER BY line_no", invoiceId)(r =>
      (r.getString(1), r.getLong(2), r.getInt(3), BigDecimal(r.getString(4)), r.getLong(5)))
    for (desc, price, _, _, _) <- lines do
      val earlier = q("""SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY l.unit_price_cents) FROM invoice_lines l JOIN invoices i USING (invoice_id)
                         WHERE i.tenant_id=? AND i.customer_id=? AND l.description=? AND i.invoice_id <> ? AND i.invoice_date < ?""", tenant, cust, desc, invoiceId, date)(r =>
        Option(r.getObject(1)).map(_ => r.getDouble(1))).flatten.headOption
      earlier.filter(e => price > e * 1.05).foreach(e => out += Defect("price", f"$desc at ${Explain.money(price, ccy)} is ${(price / e - 1) * 100}%.0f%% above this customer's usual price"))

    // 4. tax arithmetic (India: GST is 0, 5, 12, 18 or 28 percent of the taxable value)
    if ccy == "INR" && tenantCountry == "IN" && custCountry == "IN" then
      val tax = amount - taxable
      val fits = List(0, 5, 12, 18, 28).exists(rate => math.abs(tax - taxable * rate / 100) <= 100)
      if !fits then out += Defect("gst", s"tax ${Explain.money(tax, ccy)} is not a GST rate of the taxable value")
      if lines.nonEmpty then
        val computed = lines.map((_, p, rate, qty, disc) => ((qty * p).setScale(0, BigDecimal.RoundingMode.HALF_UP).toLong - disc) * (10000 + rate) / 10000).sum
        if math.abs(computed - amount) > 100 * lines.size then out += Defect("line_total", s"lines add up to ${Explain.money(computed, ccy)}, the invoice says ${Explain.money(amount, ccy)}")
      if gstin.isEmpty && segment.exists(_ != "consumer") then out += Defect("gstin_missing", "B2B customer without a GSTIN: the buyer cannot claim input credit")

    // 5. duplicates
    q("""SELECT invoice_id FROM invoices WHERE tenant_id=? AND customer_id=? AND amount_cents=? AND invoice_id <> ? AND abs(invoice_date - ?::date) <= 7 LIMIT 3""",
      tenant, cust, amount, invoiceId, date)(_.getString(1)).foreach(d => out += Defect("duplicate", s"same customer and amount as $d within a week"))

    // dispute risk: logistic on the customer's deduction rate, defects and size
    val (invoices, deducted) = q("""SELECT count(DISTINCT i.invoice_id), count(DISTINCT d.invoice_id) FROM invoices i LEFT JOIN deductions d USING (invoice_id)
                                   WHERE i.tenant_id=? AND i.customer_id=?""", tenant, cust)(r => (r.getLong(1), r.getLong(2))).head
    val typical = q("SELECT coalesce(avg(amount_cents),1) FROM invoices WHERE tenant_id=? AND customer_id=?", tenant, cust)(_.getDouble(1)).head
    val rate = if invoices > 0 then deducted.toDouble / invoices else 0.1
    val d = out.result()
    val z = -2.4 + 6.0 * rate + 0.8 * d.size + 0.4 * math.log((amount / typical).max(0.1))
    (d, ((1.0 / (1.0 + math.exp(-z))) * 100).round / 100.0)

  def check(tenant: String, invoiceId: String): Check =
    Platform.migrate()
    val (d, risk) = defects(tenant, invoiceId)
    val prior = get(tenant, invoiceId)
    val status = prior.map(_.status).filter(_ == "released").getOrElse(if d.isEmpty then "draft" else "blocked")
    Db.use(db => Db.exec(db,
      """INSERT INTO invoice_checks(invoice_id, tenant_id, status, defects, dispute_risk) VALUES (?,?,?,?::jsonb,?)
         ON CONFLICT (invoice_id) DO UPDATE SET status=EXCLUDED.status, defects=EXCLUDED.defects, dispute_risk=EXCLUDED.dispute_risk, checked_at=now()""",
      invoiceId, tenant, status, ujson.Arr.from(d.map(_.json)).render(), risk))
    get(tenant, invoiceId).get

  def get(tenant: String, invoiceId: String): Option[Check] =
    Platform.migrate()
    q("""SELECT k.invoice_id, i.customer_id, i.currency, i.amount_cents, k.status, k.defects::text, coalesce(k.dispute_risk,0), k.override_reason, k.released_by
         FROM invoice_checks k JOIN invoices i USING (invoice_id) WHERE k.tenant_id=? AND k.invoice_id=?""", tenant, invoiceId)(row).headOption

  private def row(r: java.sql.ResultSet) = Check(r.getString(1), r.getString(2), r.getString(3), r.getLong(4), r.getString(5),
    ujson.read(r.getString(6)).arr.toList.map(j => Defect(j("code").str, j("detail").str)), r.getDouble(7), Option(r.getString(8)), Option(r.getString(9)))

  def list(tenant: String, status: Option[String]): List[Check] =
    Platform.migrate()
    q("""SELECT k.invoice_id, i.customer_id, i.currency, i.amount_cents, k.status, k.defects::text, coalesce(k.dispute_risk,0), k.override_reason, k.released_by
         FROM invoice_checks k JOIN invoices i USING (invoice_id) WHERE k.tenant_id=? AND (?::text IS NULL OR k.status=?) ORDER BY k.status, k.dispute_risk DESC LIMIT 500""",
      tenant, status, status)(row)

  /** Check the invoices raised in the last `days` days that were not released yet. */
  def checkRecent(tenant: String, days: Int = 7): Int =
    Platform.migrate()
    val ids = q("""SELECT i.invoice_id FROM invoices i LEFT JOIN invoice_checks k USING (invoice_id)
                   WHERE i.tenant_id=? AND i.invoice_date >= current_date - ? AND coalesce(k.status,'draft') <> 'released' ORDER BY i.invoice_date DESC LIMIT 2000""",
      tenant, days)(_.getString(1))
    ids.foreach(check(tenant, _))
    ids.size

  /** Release to the customer. Defects block release unless an override reason is written. */
  def release(tenant: String, invoiceId: String, by: String, overrideReason: Option[String]): Check =
    val c = check(tenant, invoiceId)
    if c.status == "released" then throw ToolError("already_released", s"$invoiceId was released by ${c.releasedBy.getOrElse("?")}")
    if c.defects.nonEmpty && overrideReason.forall(_.trim.length < 10) then
      throw ToolError("blocked", s"$invoiceId has ${c.defects.size} defect(s): fix them or write an override reason (at least 10 characters)")
    if Policy.killed(Policy.get(tenant), "invoice_quality") && c.defects.nonEmpty then
      throw ToolError("module_off", "invoice quality is switched off: only defect-free invoices can be released")
    Db.use(db => Db.exec(db, "UPDATE invoice_checks SET status='released', override_reason=?, released_by=?, released_at=now() WHERE invoice_id=?",
      overrideReason.map(_.trim).filter(_.nonEmpty).orNull, by, invoiceId))
    Audit.log(tenant, by, if c.defects.nonEmpty then "invoice.released_with_override" else "invoice.released", invoiceId,
      ujson.Obj("defects" -> ujson.Arr.from(c.defects.map(_.json)), "override" -> overrideReason.getOrElse(""), "dispute_risk" -> c.disputeRisk))
    Outbox.emit(tenant, "invoice.released", invoiceId, ujson.Obj("invoice_id" -> invoiceId, "currency" -> c.currency, "amount_cents" -> c.amount))
    get(tenant, invoiceId).get
