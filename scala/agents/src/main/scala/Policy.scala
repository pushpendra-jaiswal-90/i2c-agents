package i2c.agents

import java.util.UUID

/** The per-tenant policy behind the trust layer and the model gateway.
  *
  *  - autonomy: one rung of the ladder per task: shadow -> suggest -> auto_review -> auto
  *  - kill_switches: per module; on means no automatic work in that module at all
  *  - period_freeze: stops every automatic posting while the books close
  *  - thresholds: confidence needed to auto-post, per exception type
  *  - materiality: largest amount (minor units) posted without a person, per currency
  *  - strategic_accounts: customers whose payments always go to a person
  *  - audit_sample_bps: share of automatic postings pulled into review afterwards (auto_review samples more)
  *  - model: providers the tenant's data may go to, the provider per task, and a monthly token budget
  *
  * Changes that make the system more careful (switch a module off, freeze, lower autonomy, raise a threshold) apply
  * at once. Changes that loosen control go through a change request that a different person approves. The Owner role
  * may approve its own request: that is the one recorded exception to segregation of duties. */
object Policy:
  val tasks = List("cash_application", "deductions", "collections", "credit", "invoice_release", "promises")
  val modules = List("cash_application", "deductions", "collections", "credit", "invoice_quality", "practice")
  val ladder = List("shadow", "suggest", "auto_review", "auto")
  val providers = List("local", "anthropic")
  val modelTasks = List("explanation", "exception_reasoning", "credit_memo", "drafting", "extraction", "reply_reading")

  def defaults(baseCurrency: String): ujson.Obj = ujson.Obj(
    "autonomy" -> ujson.Obj("cash_application" -> "shadow", "deductions" -> "suggest", "collections" -> "suggest", "credit" -> "suggest",
      "invoice_release" -> "suggest", "promises" -> "auto"),
    "kill_switches" -> ujson.Obj.from(modules.map(_ -> ujson.Bool(false))),
    "period_freeze" -> ujson.Obj("active" -> false, "until" -> ujson.Null, "reason" -> ""),
    "thresholds" -> ujson.Obj("default" -> Config.minConfidenceToPost, "clean" -> 0.90, "tds_withheld" -> 0.90, "bank_charges" -> 0.92,
      "short_pay" -> 0.95, "partial" -> 0.95),
    // the claim-reference question is open: until someone decides, short pays matched only by a claim reference go to a person
    "claim_reference_auto_post" -> false,
    // largest amount posted with no person (the gateway's named-approver threshold sits at the same level by default)
    "materiality" -> ujson.Obj("USD" -> 25000000L, "EUR" -> 25000000L, "GBP" -> 25000000L, "INR" -> 2000000000L, "default" -> 25000000L),
    "bank_charge_review" -> ujson.Obj("USD" -> 10000L, "EUR" -> 10000L, "INR" -> 800000L, "default" -> 10000L),
    "strategic_accounts" -> ujson.Arr(),
    "audit_sample_bps" -> 200,
    "auto_review_sample_bps" -> 2000,
    "anomaly_multiple" -> 3.0,
    "owner_role_enabled" -> sys.env.get("I2C_DEMO").contains("true"),
    "legal_hold" -> false,
    "promise_grace_days" -> 2,
    "role_ceilings" -> ujson.Obj(
      "currency" -> baseCurrency,
      "cash_analyst_post" -> (if baseCurrency == "INR" then 400000000L else 5000000L),
      "deductions_write_off" -> (if baseCurrency == "INR" then 8000000L else 100000L),
      "credit_raise" -> (if baseCurrency == "INR" then 2000000000L else 25000000L),
      "refund_approve" -> (if baseCurrency == "INR" then 2000000000L else 25000000L)),
    "model" -> ujson.Obj(
      "providers_allowed" -> ujson.Arr("local", "anthropic"),
      "routes" -> ujson.Obj("explanation" -> "anthropic:claude-sonnet-5-5", "exception_reasoning" -> "anthropic:claude-opus-5-5",
        "credit_memo" -> "anthropic:claude-opus-5-5", "drafting" -> "anthropic:claude-sonnet-5-5", "extraction" -> "anthropic:claude-sonnet-5-5",
        "reply_reading" -> "anthropic:claude-sonnet-5-5"),
      "monthly_token_budget" -> 2000000L,
      "redact" -> true))

  private def baseCurrency(tenant: String): String =
    Db.use(db => Db.rows(db, "SELECT base_currency FROM tenants WHERE tenant_id=?", tenant)(_.getString(1))).headOption.getOrElse("USD")

  /** Stored policy merged over the defaults, so a key added in a later release has a value for old tenants. */
  def get(tenant: String): ujson.Obj =
    Platform.migrate()
    val stored = Db.use(db => Db.rows(db, "SELECT policy::text FROM tenant_policy WHERE tenant_id=?", tenant)(r => ujson.read(r.getString(1)))).headOption
    merge(defaults(baseCurrency(tenant)), stored.getOrElse(ujson.Obj())).asInstanceOf[ujson.Obj]

  def version(tenant: String): Int =
    Db.use(db => Db.rows(db, "SELECT version FROM tenant_policy WHERE tenant_id=?", tenant)(_.getInt(1))).headOption.getOrElse(0)

  def merge(base: ujson.Value, over: ujson.Value): ujson.Value = (base, over) match
    case (b: ujson.Obj, o: ujson.Obj) =>
      val out = ujson.Obj.from(b.value)
      o.value.foreach((k, v) => out(k) = if out.value.contains(k) then merge(out(k), v) else v)
      out
    case (_, o) => o

  // ---------- reading the policy ----------
  def autonomy(p: ujson.Obj, task: String): String = p("autonomy").obj.get(task).map(_.str).getOrElse("suggest")
  def killed(p: ujson.Obj, module: String): Boolean = p("kill_switches").obj.get(module).exists(_.bool)
  def frozen(p: ujson.Obj): Boolean =
    val f = p("period_freeze")
    f("active").bool && f.obj.get("until").flatMap(_.strOpt).forall(u => !java.time.LocalDate.now().isAfter(java.time.LocalDate.parse(u)))
  def threshold(p: ujson.Obj, exceptionType: String): Double =
    p("thresholds").obj.get(exceptionType).map(_.num).getOrElse(p("thresholds")("default").num)
  def perCurrency(p: ujson.Obj, key: String, ccy: String): Long =
    p(key).obj.get(ccy).orElse(p(key).obj.get("default")).map(_.num.toLong).getOrElse(Long.MaxValue)
  def strategic(p: ujson.Obj, customer: String): Boolean = p("strategic_accounts").arr.exists(_.str == customer)
  def ceiling(p: ujson.Obj, key: String): Long = p("role_ceilings").obj.get(key).map(_.num.toLong).getOrElse(Long.MaxValue)

  // ---------- changing the policy ----------
  /** True when `after` is at least as careful as `before` on every key that changed. */
  def tightens(before: ujson.Obj, after: ujson.Obj): Boolean =
    def rung(s: String) = ladder.indexOf(s)
    val autonomyOk = tasks.forall(t => rung(autonomy(after, t)) <= rung(autonomy(before, t)))
    val killOk = modules.forall(m => killed(after, m) || !killed(before, m))
    val freezeOk = !(before("period_freeze")("active").bool && !after("period_freeze")("active").bool)
    val thresholdsOk = (before("thresholds").obj.keySet ++ after("thresholds").obj.keySet).forall(k =>
      after("thresholds").obj.get(k).map(_.num).getOrElse(0.0) >= before("thresholds").obj.get(k).map(_.num).getOrElse(0.0))
    val materialityOk = (before("materiality").obj.keySet ++ after("materiality").obj.keySet).forall(k =>
      after("materiality").obj.get(k).map(_.num).getOrElse(Double.MaxValue) <= before("materiality").obj.get(k).map(_.num).getOrElse(Double.MaxValue))
    val sampleOk = after("audit_sample_bps").num >= before("audit_sample_bps").num && after("auto_review_sample_bps").num >= before("auto_review_sample_bps").num
    val strategicOk = before("strategic_accounts").arr.map(_.str).toSet.subsetOf(after("strategic_accounts").arr.map(_.str).toSet)
    val providersOk = after("model")("providers_allowed").arr.map(_.str).toSet.subsetOf(before("model")("providers_allowed").arr.map(_.str).toSet)
    val budgetOk = after("model")("monthly_token_budget").num <= before("model")("monthly_token_budget").num
    val redactOk = after("model")("redact").bool || !before("model")("redact").bool
    val claimOk = !after("claim_reference_auto_post").bool || before("claim_reference_auto_post").bool
    val holdOk = after("legal_hold").bool || !before("legal_hold").bool
    val ownerOk = !after("owner_role_enabled").bool || before("owner_role_enabled").bool
    val routesSame = after("model")("routes") == before("model")("routes")
    val ceilingsOk = before("role_ceilings").obj.keySet.filter(_ != "currency").forall(k =>
      after("role_ceilings").obj.get(k).map(_.num).getOrElse(0.0) <= before("role_ceilings")(k).num)
    val otherSame = Seq("anomaly_multiple", "promise_grace_days").forall(k => after(k) == before(k)) &&
      after("bank_charge_review") == before("bank_charge_review")
    autonomyOk && killOk && freezeOk && thresholdsOk && materialityOk && sampleOk && strategicOk && providersOk && budgetOk &&
      redactOk && claimOk && holdOk && ownerOk && routesSame && ceilingsOk && otherSame

  def validate(p: ujson.Obj): Unit =
    for t <- tasks do if !ladder.contains(autonomy(p, t)) then throw ToolError("invalid_policy", s"autonomy for $t must be one of ${ladder.mkString(", ")}")
    for (k, v) <- p("thresholds").obj do
      if v.num < 0.5 || v.num > 1.0 then throw ToolError("invalid_policy", s"threshold $k must be between 0.50 and 1.00")
    if p("audit_sample_bps").num < 0 || p("audit_sample_bps").num > 10000 then throw ToolError("invalid_policy", "audit sampling is 0 to 10,000 basis points")
    for pr <- p("model")("providers_allowed").arr do if !providers.contains(pr.str) then throw ToolError("invalid_policy", s"unknown provider ${pr.str}")
    for (task, route) <- p("model")("routes").obj do
      if !modelTasks.contains(task) then throw ToolError("invalid_policy", s"unknown model task $task")
      if !providers.contains(route.str.takeWhile(_ != ':')) then throw ToolError("invalid_policy", s"route for $task names an unknown provider")

  private def store(tenant: String, p: ujson.Obj, by: String): Unit =
    Db.use(db => Db.exec(db,
      """INSERT INTO tenant_policy(tenant_id, policy, version, updated_by) VALUES (?,?::jsonb,1,?)
         ON CONFLICT (tenant_id) DO UPDATE SET policy=EXCLUDED.policy, version=tenant_policy.version+1, updated_by=EXCLUDED.updated_by, updated_at=now()""",
      tenant, p.render(), by))

  final case class ChangeOutcome(status: String, requestId: Option[String], message: String)

  /** Propose a change. Tightening applies at once; loosening waits for a second person. */
  def propose(tenant: String, patch: ujson.Obj, by: String, reason: String): ChangeOutcome =
    if by.trim.length < 2 then throw ToolError("name_required", "say who is changing the policy")
    if reason.trim.length < 5 then throw ToolError("reason_required", "give a reason for the change (at least 5 characters)")
    val before = get(tenant)
    val after = merge(before, patch).asInstanceOf[ujson.Obj]
    validate(after)
    if after == before then return ChangeOutcome("unchanged", None, "nothing changed")
    if tightens(before, after) then
      store(tenant, after, by.trim)
      Audit.log(tenant, by.trim, "policy.tightened", "policy", ujson.Obj("reason" -> reason.trim, "patch" -> patch), Some(before), Some(after))
      Outbox.emit(tenant, "policy.changed", "policy", ujson.Obj("by" -> by.trim, "direction" -> "tighten"))
      ChangeOutcome("applied", None, "applied at once: it only makes the system more careful")
    else
      val id = s"CR-${UUID.randomUUID().toString.take(8)}"
      Db.use(db => Db.exec(db, "INSERT INTO change_requests(id, tenant_id, kind, subject, payload, before, reason, proposed_by) VALUES (?,?,?,?,?::jsonb,?::jsonb,?,?)",
        id, tenant, "policy", "policy", patch.render(), before.render(), reason.trim, by.trim))
      Audit.log(tenant, by.trim, "policy.proposed", id, ujson.Obj("reason" -> reason.trim, "patch" -> patch))
      ChangeOutcome("pending", Some(id), s"$id waits for a different person to approve it")

  /** Approve or reject a pending change. The approver must not be the proposer, unless `ownerException` (the Owner
    * role, when the tenant allows it). */
  def decide(tenant: String, id: String, approver: String, approve: Boolean, ownerException: Boolean = false): ChangeOutcome =
    val row = Db.use(db => Db.rows(db, "SELECT kind, payload::text, proposed_by, status FROM change_requests WHERE tenant_id=? AND id=?", tenant, id)(r =>
      (r.getString(1), ujson.read(r.getString(2)).obj, r.getString(3), r.getString(4)))).headOption
    val (kind, patch, proposer, status) = row.getOrElse(throw ToolError("not_found", s"no change request $id"))
    if kind != "policy" then throw ToolError("wrong_kind", s"$id is a $kind request")
    if status != "pending" then throw ToolError("already_decided", s"$id is $status")
    val self = proposer.equalsIgnoreCase(approver.trim)
    if self && !ownerException then throw ToolError("segregation_of_duties", s"$proposer proposed $id; a different person must approve it")
    if self && !get(tenant)("owner_role_enabled").bool then throw ToolError("owner_role_disabled", "the Owner role is switched off for this tenant")
    if approve then
      val before = get(tenant)
      val after = merge(before, patch).asInstanceOf[ujson.Obj]
      validate(after)
      // autonomy is earned: raising cash application to automatic needs a passing evaluation report
      val raised = ladder.indexOf(autonomy(after, "cash_application")) > ladder.indexOf(autonomy(before, "cash_application")) &&
        ladder.indexOf(autonomy(after, "cash_application")) >= 2
      if raised && !EvalGate.canPromote(tenant,after,Settings.get(tenant)) then
        throw ToolError("no_evidence", "A current passing shadow report for this company, model and policy is required. Only evaluated exception types may post.")
      store(tenant, after, approver.trim)
      Db.use(db => Db.exec(db, "UPDATE change_requests SET status='applied', decided_by=?, decided_at=now(), owner_exception=? WHERE id=?", approver.trim, self, id))
      Audit.log(tenant, approver.trim, if self then "policy.applied_by_owner" else "policy.applied", id,
        ujson.Obj("proposed_by" -> proposer, "owner_exception" -> self), Some(before), Some(after))
      Outbox.emit(tenant, "policy.changed", "policy", ujson.Obj("by" -> approver.trim, "request" -> id, "direction" -> "loosen"))
      ChangeOutcome("applied", Some(id), s"$id applied")
    else
      Db.use(db => Db.exec(db, "UPDATE change_requests SET status='rejected', decided_by=?, decided_at=now(), owner_exception=? WHERE id=?", approver.trim, self, id))
      Audit.log(tenant, approver.trim, "policy.rejected", id, ujson.Obj("proposed_by" -> proposer))
      ChangeOutcome("rejected", Some(id), s"$id rejected")

  def pending(tenant: String): List[ujson.Obj] =
    Platform.migrate()
    Db.use(db => Db.rows(db,
      "SELECT id, kind, subject, payload::text, reason, proposed_by, to_char(proposed_at,'YYYY-MM-DD HH24:MI'), status, coalesce(decided_by,''), owner_exception FROM change_requests WHERE tenant_id=? ORDER BY proposed_at DESC LIMIT 100", tenant)(r =>
      ujson.Obj("id" -> r.getString(1), "kind" -> r.getString(2), "subject" -> r.getString(3), "payload" -> ujson.read(r.getString(4)),
        "reason" -> r.getString(5), "proposedBy" -> r.getString(6), "proposedAt" -> r.getString(7), "status" -> r.getString(8),
        "decidedBy" -> r.getString(9), "ownerException" -> r.getBoolean(10))))
