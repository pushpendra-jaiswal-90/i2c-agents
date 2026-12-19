package i2c.agents

/** The trust layer. A proposal from an agent (here: the matcher's result for one payment) may post without a person
  * only when all seven controls pass, in this order:
  *
  *   1. schema      the proposal is well formed
  *   2. balancing   cash applied plus on-account equals the bank amount; no invoice is over-applied
  *   3. evidence    every invoice id came back from a tool call in this run (open items or remittance)
  *   4. policy      autonomy rung, kill switch, period-end freeze, materiality, strategic accounts, bank-charge review
  *   5. confidence  calibrated score at or above the threshold for this exception type
  *   6. anomaly     the amount is in line with this customer's history
  *   7. sampling    a deterministic share of automatic postings is pulled into review afterwards
  *
  * Models propose; this object decides. It never writes: CashApp acts on the outcome through the one ledger writer. */
object Trust:
  final case class Control(name: String, passed: Boolean, detail: String):
    def json: ujson.Obj = ujson.Obj("control" -> name, "passed" -> passed, "detail" -> detail)

  /** Outcome: what happens to the payment, the rung that applied, every control result, and whether it is sampled. */
  final case class Outcome(action: String, autonomy: String, controls: List[Control], sampled: Boolean, candidate: Boolean, scope: String):
    def passedAll: Boolean = controls.forall(_.passed)
    def json: ujson.Obj = ujson.Obj("action" -> action, "autonomy" -> autonomy, "sampled" -> sampled,
      "candidate" -> candidate, "scope" -> scope, "controls" -> ujson.Arr.from(controls.map(_.json)))

  private def long(v: ujson.Value, k: String): Long = v.obj.get(k).filter(_ != ujson.Null).map(_.num.toLong).getOrElse(0L)

  /** @param item      the bank item as read from the statement or notification
    * @param m         the matcher's proposal
    * @param openItems invoices returned by erp-ar/get_open_items in this run
    * @param remLines  remittance lines returned by bank-remittance/get_remittance (or extraction) in this run
    * @param history   this customer's earlier payment amounts in the same currency */
  def evaluate(tenant: String, policy: ujson.Obj, settings: TenantSettings, customer: String, item: ujson.Value, m: ujson.Value,
               openItems: Seq[ujson.Value], remLines: Seq[ujson.Value], history: Seq[Long]): Outcome =
    val amount = item("amount_cents").num.toLong
    val ccy = item("currency").str
    val ref = item("bank_ref").str
    val exceptionType = m("exception_type").str
    val confidence = m("confidence").num
    val apps = m.obj.get("applications").map(_.arr.toList).getOrElse(Nil)
    val unapplied = long(m, "unapplied_cents")

    // 1. schema
    val schemaProblems = List.newBuilder[String]
    if apps.isEmpty then schemaProblems += "no applications"
    apps.foreach { a =>
      if a.obj.get("invoice_id").flatMap(_.strOpt).forall(_.isBlank) then schemaProblems += "an application has no invoice id"
      if long(a, "applied_cents") < 0 || long(a, "deduction_cents") < 0 || long(a, "bank_charges_cents") < 0 then schemaProblems += "negative amount"
    }
    if unapplied < 0 then schemaProblems += "negative unapplied amount"
    if confidence < 0 || confidence > 1 then schemaProblems += "confidence outside 0..1"
    val schema = Control("schema", schemaProblems.result().isEmpty, schemaProblems.result().distinct.mkString("; ").ifEmpty("well formed"))

    // 2. balancing
    val applied = apps.map(long(_, "applied_cents")).sum
    val open = openItems.map(o => o("invoice_id").str -> long(o, "open_cents")).toMap
    val over = apps.flatMap { a =>
      val inv = a("invoice_id").str
      val need = long(a, "applied_cents") + long(a, "deduction_cents") + long(a, "bank_charges_cents")
      open.get(inv).filter(need > _).map(o => s"$inv needs $need but has $o open")
    }
    val balanced = applied + unapplied == amount
    val balancing = Control("balancing", balanced && over.isEmpty,
      if !balanced then s"applied $applied + on account $unapplied <> bank amount $amount"
      else if over.nonEmpty then over.mkString("; ") else "cash plus on-account equals the bank amount; no invoice over-applied")

    // 3. evidence: identifiers must come from tool results of this run
    val seen = open.keySet ++ remLines.flatMap(_.obj.get("invoice_ref").flatMap(_.strOpt))
    val ungrounded = apps.map(_("invoice_id").str).filterNot(open.contains)
    val evidence = Control("evidence", ungrounded.isEmpty,
      if ungrounded.isEmpty then s"${apps.size} invoice id(s) all returned by get_open_items"
      else s"not returned by a tool: ${ungrounded.mkString(", ")}" + (if ungrounded.exists(seen.contains) then " (seen only in the remittance)" else ""))

    // 4. policy
    val rung = Policy.autonomy(policy, "cash_application")
    val effectiveRung = if !settings.autoPost && Policy.ladder.indexOf(rung) > 1 then "suggest" else rung
    val charges = apps.map(long(_, "bank_charges_cents")).sum
    val claimOnly = apps.nonEmpty && apps.forall(a => a.obj.get("match_method").flatMap(_.strOpt).exists(_.contains("claim")))
    val scope = EvalGate.scope(policy,settings)
    val automatic = Policy.ladder.indexOf(effectiveRung) >= 2
    val processor = item.obj.get("processor").flatMap(_.strOpt)
    val source = processor.map("processor:"+_).getOrElse("bank")
    val enabled = automatic && EvalGate.authorized(tenant,exceptionType,policy,settings,source)
    val policyIssues = List(
      Option.when(Policy.killed(policy, "cash_application"))("kill switch is on for cash application"),
      Option.when(Policy.frozen(policy))("period-end freeze is active"),
      Option.when(Policy.strategic(policy, customer))(s"$customer is a strategic account"),
      Option.when(charges > Policy.perCurrency(policy, "bank_charge_review", ccy))("bank charges or exchange difference above the review limit"),
      Option.when(!Config.autoPostTypes.contains(exceptionType))(s"'$exceptionType' is not an auto-post type"),
      Option.when(claimOnly && !policy("claim_reference_auto_post").bool)("matched by claim reference only (open policy question: review)"),
    ).flatten
    val material = amount > Policy.perCurrency(policy, "materiality", ccy)
    val problems = policyIssues ++ Option.when(!enabled)(if automatic then "No current evidence for this exception type" else s"autonomy is '$effectiveRung'")
    val policyControl = Control("policy", problems.isEmpty,
      if problems.nonEmpty then problems.mkString("; ")
      else if material then s"autonomy '$effectiveRung'; above the materiality limit for $ccy, so a named approver signs before it posts"
      else s"autonomy '$effectiveRung', within limits")

    // 5. confidence
    val threshold = math.max(Policy.threshold(policy, exceptionType), settings.minConfidence)
    val confidenceControl = Control("confidence", confidence >= threshold, f"$confidence%.2f against $threshold%.2f for $exceptionType")

    // 6. anomaly
    val multiple = policy("anomaly_multiple").num
    // history: this customer's earlier payments and invoice amounts (the ledger's view of what is normal for them)
    val anomalyIssue =
      if history.nonEmpty && amount > (history.max * multiple).toLong && amount > open.values.sum then Some(f"amount is more than $multiple%.1fx the largest earlier payment or invoice of this customer, and more than everything they owe")
      else if history.isEmpty then Some("no history for this customer yet")
      else None
    val anomaly = Control("anomaly", anomalyIssue.isEmpty, anomalyIssue.getOrElse(s"in line with ${history.size} earlier payment(s) and invoice(s)"))

    // 7. sampling: deterministic, so a replay gives the same answer
    val bps = if effectiveRung == "auto_review" then policy("auto_review_sample_bps").num.toInt else policy("audit_sample_bps").num.toInt
    val bucket = (java.lang.Long.parseLong(Platform.sha256(s"$tenant|$ref").take(8), 16) % 10000L).toInt
    val sampled = bucket < bps
    val sampling = Control("sampling", true, if sampled then s"selected for after-the-fact review ($bps bps)" else s"not selected ($bps bps)")

    val controls = List(schema, balancing, evidence, policyControl, confidenceControl, anomaly, sampling)
    val hardFail = !schema.passed || !balancing.passed || !evidence.passed
    val action =
      if effectiveRung == "shadow" then "shadow"
      else if hardFail then "review"
      else if controls.forall(_.passed) && material then "hold"
      else if controls.forall(_.passed) then "post"
      // everything except policy passed and the policy only stops automatic action: keep it as a suggestion
      else if confidenceControl.passed && anomaly.passed && Config.autoPostTypes.contains(exceptionType) then "suggest"
      else "review"
    val candidate = !hardFail && !material && policyIssues.isEmpty && confidenceControl.passed && anomaly.passed
    Outcome(action, effectiveRung, controls, sampled && action == "post",candidate,scope)

  extension (s: String) private def ifEmpty(other: String): String = if s.isEmpty then other else s

  /** Earlier payments and invoices of a customer, for the anomaly control. */
  def history(tenant: String, customer: String, ccy: String): List[Long] =
    Db.use(db => Db.rows(db,
      """(SELECT amount_cents FROM cases WHERE tenant_id=? AND customer_id=? AND currency=? AND status='posted' ORDER BY updated_at DESC LIMIT 200)
         UNION ALL (SELECT amount_cents FROM invoices WHERE tenant_id=? AND customer_id=? AND currency=? ORDER BY invoice_date DESC LIMIT 200)""",
      tenant, customer, ccy, tenant, customer, ccy)(_.getLong(1)))
