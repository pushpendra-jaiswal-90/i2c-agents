package i2c.agents

/** Deductions agent: each short payment the ledger split off (promotion, shortage, pricing, damage, freight, discount,
  * unexplained) is classified, researched for validity, scored for recovery, and given a dispute letter when it looks
  * invalid. It proposes; a deductions analyst accepts (write-off within their ceiling), disputes, or records recovery.
  * Earned early-payment discounts are the one case accepted automatically, while the module is switched on. */
object Deductions:
  val agentId = "deductions"
  val threatWords = """(?i)\b(legal action|lawsuit|sue|court|police|blacklist|criminal|penalt(y|ies) of|we will report)\b""".r

  def category(reason: Option[String]): String = reason.getOrElse("").toUpperCase match
    case r if r.contains("PROMO") => "promotion"
    case r if r.contains("SHORT") => "shortage"
    case r if r.contains("PRICE") => "pricing"
    case r if r.contains("DAMAGE") => "damage"
    case r if r.contains("FREIGHT") => "freight"
    case r if r.contains("DISC") => "early_payment_discount"
    case _ => "unexplained"

  final case class Row(id: Long, paymentRef: String, invoiceId: String, customer: String, currency: String, amount: Long, invoiceAmount: Long,
                       invoiceDate: java.time.LocalDate, paidOn: java.time.LocalDate, reason: Option[String], status: String)

  private def load(tenant: String, onlyNew: Boolean): List[Row] =
    Platform.migrate()
    Db.use(db => Db.rows(db,
      s"""SELECT d.id, d.payment_ref, d.invoice_id, i.customer_id, i.currency, d.amount_cents, i.amount_cents, i.invoice_date, d.created_at::date, d.reason_code, d.status
          FROM deductions d JOIN invoices i USING (invoice_id) WHERE d.tenant_id=? ${if onlyNew then "AND d.category IS NULL" else ""} ORDER BY d.id""", tenant)(r =>
      Row(r.getLong(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.getLong(6), r.getLong(7), r.getObject(8, classOf[java.time.LocalDate]),
        r.getObject(9, classOf[java.time.LocalDate]), Option(r.getString(10)), r.getString(11))))

  final case class Research(category: String, validity: String, recovery: Double, findings: List[String])

  def research(tenant: String, d: Row, all: List[Row]): Research =
    val cat = category(d.reason)
    val share = d.amount.toDouble / d.invoiceAmount.max(1)
    val findings = List.newBuilder[String]
    val duplicate = all.exists(o => o.id != d.id && o.invoiceId == d.invoiceId && category(o.reason) == cat && o.amount == d.amount)
    if duplicate then findings += s"the same ${cat.replace('_', ' ')} deduction was already taken on ${d.invoiceId}"
    val history = all.filter(o => o.customer == d.customer && o.id != d.id)
    val recoveredBefore = history.count(_.status == "recovered")
    val disputedBefore = history.count(o => o.status == "recovered" || o.status == "written_off" || o.status == "disputed")
    val validity = cat match
      case _ if duplicate => "invalid"
      case "early_payment_discount" =>
        val days = java.time.temporal.ChronoUnit.DAYS.between(d.invoiceDate, d.paidOn)
        findings += s"paid $days day(s) after the invoice; discount is ${f"${share * 100}%.2f"}% of the invoice"
        if days <= 10 && share <= 0.0201 then "valid" else "invalid"
      case "pricing" if share <= 0.005 =>
        findings += "difference is within half a percent of the invoice (rounding or a price-list lag)"; "valid"
      case "pricing" =>
        findings += f"price difference of ${share * 100}%.1f%% of the invoice: check the contract price"; "unclear"
      case "unexplained" =>
        findings += "no reason code and no remittance explaining it"; "invalid"
      case "freight" if share > 0.05 => findings += f"freight claim is ${share * 100}%.1f%% of the invoice"; "unclear"
      case other => findings += s"$other needs proof of delivery or the promotion agreement"; "unclear"
    // recovery chance: how likely the money comes back if disputed
    val base = validity match { case "invalid" => 0.75; case "unclear" => 0.45; case _ => 0.05 }
    val sizeBoost = if share > 0.05 then 0.1 else 0.0
    val historyAdj = if disputedBefore >= 3 then (recoveredBefore.toDouble / disputedBefore - 0.5) * 0.3 else 0.0
    if disputedBefore >= 3 then findings += s"$recoveredBefore of $disputedBefore earlier disputes with this customer were recovered"
    Research(cat, validity, ((base + sizeBoost + historyAdj).max(0.0).min(0.98) * 100).round / 100.0, findings.result())

  def letterTemplate(customerName: String, d: Row, r: Research): String =
    s"""Dear $customerName accounts payable team,

Your payment ${d.paymentRef} for invoice ${d.invoiceId} was short by ${Explain.money(d.amount, d.currency)}, recorded as ${r.category.replace('_', ' ')}.
${r.findings.headOption.map(f => s"Our review found that $f.").getOrElse("")}
We could not find support for this deduction. Please send the supporting document, or pay the balance of ${Explain.money(d.amount, d.currency)} against ${d.invoiceId}.

Thank you,
Accounts receivable"""

  /** A drafted letter may only mention this invoice and amounts from the ledger, and may not threaten. */
  def letterProblems(text: String, d: Row): List[String] =
    val ids = """\b[A-Z]{2,6}-[A-Z0-9-]{3,}\b""".r.findAllIn(text).toSet.filterNot(_ == d.paymentRef)
    val allowedAmounts = Set(d.amount, d.invoiceAmount)
    val amounts = Extraction.amountsIn(text)
    List(Option.when(ids.exists(_ != d.invoiceId))(s"mentions other documents: ${(ids - d.invoiceId).mkString(", ")}"),
      Option.when(!amounts.subsetOf(allowedAmounts))("mentions amounts not in the ledger"),
      threatWords.findFirstIn(text).map(w => s"threatening wording: $w")).flatten

  def draftLetter(tenant: String, customerName: String, d: Row, r: Research): String =
    val fallback = letterTemplate(customerName, d, r)
    val prompt = ujson.Obj("customer" -> customerName, "invoice" -> d.invoiceId, "payment_ref" -> d.paymentRef, "currency" -> d.currency,
      "deduction" -> Explain.money(d.amount, d.currency), "category" -> r.category, "findings" -> ujson.Arr.from(r.findings.map(ujson.Str(_))))
    val res = ModelGateway.complete(tenant, "drafting",
      "Write a short, courteous deduction dispute letter to a customer's accounts payable team. Mention only the invoice, payment reference and amount given. No threats, no legal language. Plain text.",
      prompt.render(), fallback)
    if letterProblems(res.text, d).isEmpty then res.text else fallback

  /** Classify and research new deductions; accept earned discounts automatically. */
  def run(tenant: String): Unit =
    val policy = Policy.get(tenant)
    val all = load(tenant, onlyNew = false)
    val fresh = all.filter(_.status == "open").filter(d => Db.use(db => Db.rows(db, "SELECT category IS NULL FROM deductions WHERE id=?", d.id)(_.getBoolean(1))).head)
    val names = Db.use(db => Db.rows(db, "SELECT customer_id, name FROM customers WHERE tenant_id=?", tenant)(r => r.getString(1) -> r.getString(2))).toMap
    var auto = 0
    for d <- fresh do
      val r = research(tenant, d, all)
      val letter = if r.validity != "valid" then Some(draftLetter(tenant, names.getOrElse(d.customer, d.customer), d, r)) else None
      val autoAccept = r.category == "early_payment_discount" && r.validity == "valid" && !Policy.killed(policy, "deductions") && !Policy.frozen(policy)
      Db.use(db => Db.exec(db,
        "UPDATE deductions SET customer_id=?, category=?, validity=?, recovery_score=?, research=?::jsonb, letter=?, status=?, decided_by=?, decided_at=CASE WHEN ? THEN now() END WHERE id=?",
        d.customer, r.category, r.validity, r.recovery, ujson.Arr.from(r.findings.map(ujson.Str(_))).render(), letter.orNull,
        if autoAccept then "accepted" else "open", if autoAccept then s"agent:$agentId" else null, autoAccept, d.id))
      if autoAccept then auto += 1
      Audit.log(tenant, s"agent:$agentId", if autoAccept then "deduction.accepted_automatically" else "deduction.researched", d.invoiceId,
        ujson.Obj("deduction_id" -> d.id, "category" -> r.category, "validity" -> r.validity, "recovery" -> r.recovery, "amount_cents" -> d.amount))
    println(s"deductions [$tenant]: ${fresh.size} researched, $auto earned discount(s) accepted automatically")

  /** A person acts: accept (write off), dispute (send the letter), recovered (the customer paid it back), reopen. */
  def decide(tenant: String, id: Long, action: String, by: String, note: Option[String], ceiling: Option[Long]): Unit =
    val d = load(tenant, onlyNew = false).find(_.id == id).getOrElse(throw ToolError("not_found", s"no deduction $id"))
    val next = action match
      case "accept" => "written_off"
      case "dispute" => "disputed"
      case "recovered" => "recovered"
      case "reopen" => "open"
      case other => throw ToolError("invalid_action", s"$other: accept, dispute, recovered or reopen")
    val allowed = (d.status, next) match
      case ("open", "written_off" | "disputed") => true
      case ("disputed", "recovered" | "written_off") => true
      case ("written_off" | "disputed" | "accepted", "open") => true
      case _ => false
    if !allowed then throw ToolError("invalid_transition", s"deduction $id is ${d.status}; cannot $action")
    if next == "written_off" then ceiling.filter(d.amount > _).foreach(c =>
      throw ToolError("above_ceiling", s"writing off ${Explain.money(d.amount, d.currency)} is above your limit of ${Explain.money(c, d.currency)}: ask an AR manager"))
    Db.use(db => Db.exec(db, "UPDATE deductions SET status=?, decided_by=?, decided_at=now(), note=coalesce(?, note) WHERE id=?", next, by, note.orNull, id))
    Audit.log(tenant, by, s"deduction.$next", d.invoiceId, ujson.Obj("deduction_id" -> id, "amount_cents" -> d.amount, "note" -> note.getOrElse("")),
      Some(ujson.Str(d.status)), Some(ujson.Str(next)))
    Outbox.emit(tenant, s"deduction.$next", d.invoiceId, ujson.Obj("deduction_id" -> id, "invoice_id" -> d.invoiceId, "currency" -> d.currency, "amount_cents" -> d.amount))
