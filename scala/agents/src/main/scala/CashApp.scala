package i2c.agents

import java.util.UUID

/** Cash Application agent: a fixed pipeline, not a free-roaming chatbot.
  *   ingest (any bank, any format) -> resolve payer -> remittance -> match -> disposition -> post (or pause at the gate) -> explain -> record
  */
object CashApp:
  val agentId = "cash-application"

  private def newRun() = s"run-${UUID.randomUUID().toString.take(8)}"

  def saveCase(tenant: String, c: ujson.Obj): Unit = Db.use { db =>
    Db.exec(db,
      """INSERT INTO cases(case_id, tenant_id, run_id, payment_ref, customer_id, currency, amount_cents, rail, source_format, status,
                           exception_type, confidence, match, explanation, detected_via, updated_at)
         VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb,?,?, now())
         ON CONFLICT (tenant_id, payment_ref) DO UPDATE SET run_id = EXCLUDED.run_id, status = EXCLUDED.status,
           exception_type = EXCLUDED.exception_type, confidence = EXCLUDED.confidence, match = EXCLUDED.match,
           customer_id = EXCLUDED.customer_id, explanation = EXCLUDED.explanation, updated_at = now()
         WHERE cases.status <> 'posted' OR EXCLUDED.status = 'posted'""",  // a posted case is final: a concurrent run (inbox watcher and a manual run) cannot reopen it
      c("case_id").str, tenant, c("run_id").str, c("payment_ref").str, c.obj.get("customer_id").flatMap(_.strOpt), c("currency").str,
      c("amount_cents").num.toLong, c.obj.get("rail").flatMap(_.strOpt), c.obj.get("source_format").flatMap(_.strOpt), c("status").str,
      c("exception_type").str, c("confidence").num, c("match").render(), c("explanation").str, c.obj.get("detected_via").flatMap(_.strOpt))
    Platform.migrate()
    Db.exec(db, "UPDATE cases SET controls = coalesce(?::jsonb, controls), sampled = (sampled OR ?), autonomy = coalesce(?, autonomy), memory_read = coalesce(?::jsonb, memory_read) WHERE tenant_id=? AND payment_ref=? AND (status <> 'posted' OR ? = 'posted')",
      c.obj.get("controls").map(_.render()).orNull, c.obj.get("sampled").exists(_.boolOpt.contains(true)),
      c.obj.get("controls").flatMap(_.obj.get("autonomy")).flatMap(_.strOpt).orNull,
      c.obj.get("memory_read").map(_.render()).orNull, tenant, c("payment_ref").str, c("status").str)
    // on-account cash is tracked until it is re-applied or refunded
    val unapplied = c("match").obj.get("unapplied_cents").map(_.num.toLong).getOrElse(0L)
    if c("status").str == "posted" && unapplied > 0 then
      Db.exec(db, "INSERT INTO on_account(tenant_id, payment_ref, customer_id, currency, amount_cents, kind, by_whom) SELECT ?,?,?,?,?,'held','agent:cash-application' WHERE NOT EXISTS (SELECT 1 FROM on_account WHERE tenant_id=? AND payment_ref=? AND kind='held')",
        tenant, c("payment_ref").str, c.obj.get("customer_id").flatMap(_.strOpt), c("currency").str, unapplied, tenant, c("payment_ref").str)
    if c("status").str == "posted" then
      Outbox.emitIn(db, tenant, "cash.posted", c("payment_ref").str, ujson.Obj("payment_ref" -> c("payment_ref"), "customer_id" -> c.obj.getOrElse("customer_id", ujson.Null),
        "currency" -> c("currency"), "amount_cents" -> c("amount_cents"), "unapplied_cents" -> unapplied,
        "applications" -> c("match").obj.getOrElse("applications", ujson.Arr())), Some(s"cash.posted:$tenant:${c("payment_ref").str}"))
  }

  /** Dry-run first, then post. Returns the resulting case status. */
  def post(mcp: Mcp, tenant: String, c: ujson.Obj, approvalToken: Option[String] = None, dryRunOnly: Boolean = false): String =
    val m = c("match")
    val args = ujson.Obj("tenant_id" -> tenant, "payment_ref" -> c("payment_ref").str, "idempotency_key" -> s"cashapp:$tenant:${c("payment_ref").str}",
      "currency" -> c("currency").str, "total_cents" -> (c("amount_cents").num.toLong - m("unapplied_cents").num.toLong),
      "applications" -> m("applications"), "dry_run" -> true)
    mcp.call("erp-ar", "post_application", args) // validates against live balances, writes nothing
    if dryRunOnly then return "valid"
    approvalToken.foreach(t => args("approval_token") = t)
    args("dry_run") = false
    try
      mcp.call("erp-ar", "post_application", args)
      "posted"
    catch case e: ToolError if e.code == "approval_required" => "awaiting_approval" // `resume` picks it up after sign-off

  def process(mcp: Mcp, tenant: String, runId: String, item: ujson.Value, settings: TenantSettings = Settings.default): ujson.Obj =
    val ref = item("bank_ref").str
    val ccy = item("currency").str
    val amount = item("amount_cents").num.toLong
    def opt(k: String) = item.obj.get(k).flatMap(_.strOpt)
    val base = ujson.Obj("case_id" -> s"CASE-$tenant-$ref".take(120), "run_id" -> runId, "payment_ref" -> ref, "currency" -> ccy,
      "amount_cents" -> amount, "rail" -> item("rail").str, "source_format" -> item("source_format").str)

    // 1. Who paid? The bank file may say (BAI2 customer ref); otherwise resolve from VA, VPA, account or name.
    val (customer, tdsFromPayer) = opt("customer_id") match
      case Some(cid) => (Some(cid), None)
      case None =>
        val r = mcp.call("erp-ar", "resolve_payer", ujson.Obj("tenant_id" -> tenant, "virtual_account" -> opt("virtual_account").map(ujson.Str(_)).getOrElse(ujson.Null),
          "vpa" -> opt("vpa").map(ujson.Str(_)).getOrElse(ujson.Null), "account" -> opt("counterparty_account").map(ujson.Str(_)).getOrElse(ujson.Null),
          "name" -> opt("counterparty_name").map(ujson.Str(_)).getOrElse(ujson.Null),
          "narrative" -> opt("narrative").map(ujson.Str(_)).getOrElse(ujson.Null)))
        if r("found").bool then (Some(r("customer_id").str), Some(r("tds_rates_bps"))) else (None, None)

    customer match
      case None =>
        val m = ujson.Obj("applications" -> ujson.Arr(), "exception_type" -> "unknown_payer", "unapplied_cents" -> amount,
          "deduction_total_cents" -> 0, "confidence" -> 0.0,
          "notes" -> ujson.Arr(s"no customer matches this payer (${Seq(opt("counterparty_name"), opt("vpa"), opt("virtual_account"), opt("counterparty_account")).flatten.mkString(", ")})"))
        val c = base ++ ujson.Obj("customer_id" -> ujson.Null, "exception_type" -> "unknown_payer", "confidence" -> 0.0, "match" -> m, "status" -> "needs_review")
        c("explanation") = Explain.explain(c, tenant)
        c
      case Some(cust) =>
        // 2. Remittance: EDI 820, or structured remittance inside the bank message.
        val rem = mcp.call("bank-remittance", "get_remittance", ujson.Obj("tenant_id" -> tenant, "bank_ref" -> ref))
        // remittance read from a PDF or an email (field-checked) stands in when the bank message carries none
        val lines = if rem("found").bool then rem("remittance")("lines") else Extraction.linesFor(tenant, cust, ccy, amount, ref)
        val open = mcp.call("erp-ar", "get_open_items", ujson.Obj("tenant_id" -> tenant, "customer_id" -> cust))
        val rates = tdsFromPayer.getOrElse(open("tds_rates_bps"))
        // 3. Deterministic match in Rust: references in the narration, TDS, bank charges, transpositions.
        val m = mcp.call("scoring", "match_payment", ujson.Obj(
          "amount_cents" -> amount, "remittance_lines" -> lines,
          "open_items" -> ujson.Arr.from(open("items").arr.map(o => ujson.Obj("invoice_id" -> o("invoice_id"), "customer_id" -> o("customer_id"),
            "open_cents" -> o("open_cents"), "taxable_cents" -> o("taxable_cents"), "currency" -> o("currency")))),
          "context" -> ujson.Obj("currency" -> ccy, "narrative" -> (opt("narrative").getOrElse("") + " " + opt("end_to_end_id").getOrElse("")).trim,
            "charges_cents" -> item.obj.get("charges_cents").map(_.num.toLong).getOrElse(0L), "tds_rates_bps" -> rates)))
        val c = base ++ ujson.Obj("customer_id" -> cust, "exception_type" -> m("exception_type").str, "confidence" -> m("confidence").num,
          "match" -> m, "status" -> "needs_review")
        // 4. Code disposes: the trust layer runs its seven controls on the proposal. Only when all pass, and the
        //    autonomy rung for cash application allows it, does the payment post without a person.
        val policy0 = Policy.get(tenant)
        val facts = Memory.approved(tenant, cust)
        val policy = if facts.exists(f => f.key == "strategic_account" && f.value == "true") then
          ujson.Obj.from(policy0.value ++ Seq("strategic_accounts" -> ujson.Arr.from(policy0("strategic_accounts").arr :+ ujson.Str(cust)))) else policy0
        val outcome = Trust.evaluate(tenant, policy, settings, cust, item, m, open("items").arr.toSeq, lines.arr.toSeq, Trust.history(tenant, cust, ccy))
        c("controls") = outcome.json
        c("memory_read") = ujson.Arr.from(facts.map(f => ujson.Obj("id" -> f.id, "key" -> f.key, "version" -> f.version)))
        c("decision") = ujson.Obj("auto_post" -> settings.autoPost, "threshold" -> Policy.threshold(policy, m("exception_type").str).max(settings.minConfidence),
          "autonomy" -> outcome.autonomy, "action" -> outcome.action, "failed" -> ujson.Arr.from(outcome.controls.filterNot(_.passed).map(x => ujson.Str(x.name))))
        outcome.action match
          case "post" =>
            try
              c("status") = post(mcp, tenant, c)
              if outcome.sampled then c("sampled") = true
            catch case e: ToolError =>
              c("status") = "needs_review"
              m("notes").arr += ujson.Str(s"posting refused: ${e.code}")
          case "hold" =>
            // every control passed but the amount is material: a named approver signs, then `cash resume` posts it
            try
              post(mcp, tenant, c, dryRunOnly = true)
              c("status") = "awaiting_approval"
            catch case e: ToolError =>
              c("status") = "needs_review"
              m("notes").arr += ujson.Str(s"posting refused: ${e.code}")
          case "suggest" =>
            c("status") = "suggested"
            outcome.controls.filterNot(_.passed).foreach(x => m("notes").arr += ujson.Str(s"${x.name}: ${x.detail}"))
          case "shadow" =>
            c("status") = "shadow"
            m("notes").arr += ujson.Str("shadow mode: the proposal is recorded and nothing posts; a person works the payment as before")
          case _ =>
            outcome.controls.filterNot(_.passed).foreach(x => m("notes").arr += ujson.Str(s"${x.name}: ${x.detail}"))
        c("explanation") = Explain.explain(c, tenant)
        c

  extension (o: ujson.Obj) def ++(other: ujson.Obj): ujson.Obj = ujson.Obj.from(o.value ++ other.value)

  /** Cash application over the tenant's bank inbox. `onlyNew` (payment detection) processes payments seen for the first
    * time and leaves earlier ones alone; a manual run also retries everything not yet posted. A payment that arrives
    * again from another source (webhook, then statement) is recognised and never processed twice. */
  def run(tenant: String, onlyNew: Boolean = false, channel: String = "manual"): Unit =
    val runId = newRun()
    val mcp = Mcp(agentId, runId, tenant)
    val settings = Settings.get(tenant)
    val bank = mcp.call("bank-remittance", "get_bank_items", ujson.Obj("tenant_id" -> tenant, "direction" -> "CRDT"))
    val items = bank("items").arr
    println(s"$runId [$tenant]: ${items.size} receipts from ${bank("files").arr.map(_.str).mkString(", ")}" +
      (if bank("duplicates_dropped").num > 0 then s" (${bank("duplicates_dropped").num.toInt} duplicate(s) dropped)" else ""))
    println(f"  auto mode ${if settings.autoPost then "on" else "off"}, confidence threshold ${settings.minConfidence}%.2f")
    bank("errors").arr.foreach(e => println(s"  ! ${e("file").str}: ${e("error").str}"))
    val done = Db.use(db => Db.rows(db, "SELECT payment_ref FROM cases WHERE tenant_id=? AND status='posted'", tenant)(_.getString(1)).toSet)
    val hasCase = Db.use(db => Db.rows(db, "SELECT payment_ref FROM cases WHERE tenant_id=?", tenant)(_.getString(1)).toSet)
    val counts = scala.collection.mutable.TreeMap.empty[String, Int]
    var again = 0
    for item <- items do
      val ref = item("bank_ref").str
      val sighting = Detected.register(tenant, item, channel)
      // the same payment reported again in another file of this inbox (statement after webhook, intraday then end of day)
      item.obj.get("also_in").map(_.arr.toList).getOrElse(Nil).foreach { a =>
        val again = ujson.copy(item)
        again("source_format") = a("source_format"); again("source_file") = a.obj.getOrElse("source_file", ujson.Null); again("also_in") = ujson.Arr()
        Detected.register(tenant, again, channel)
      }
      val todo = sighting match
        case Detected.Sighting.SameAs(_) => again += 1; false
        case Detected.Sighting.New(_) =>
          Audit.log(tenant, s"system:$channel", "payment.detected", ref, ujson.Obj("amount_cents" -> item("amount_cents").num.toLong,
            "currency" -> item("currency").str, "rail" -> item("rail").str, "format" -> item("source_format").str,
            "file" -> item.obj.get("source_file").getOrElse(ujson.Null)))
          !done.contains(ref)
        case Detected.Sighting.Known(_) => !done.contains(ref) && (!onlyNew || !hasCase.contains(ref))
      // a processor's payout (Razorpay, Stripe ...) is not a customer payment: it settles payments already posted
      val payout = todo && (try PaymentRequests.claimBankCredit(tenant, item) catch case e: Exception => { println(s"  ! payout check: ${e.getMessage}"); false })
      if payout then counts("processor_payout") = counts.getOrElse("processor_payout", 0) + 1
      if todo && !payout then // idempotent re-runs: never touch a posted payment again
        val c = process(mcp, tenant, runId, item, settings)
        c("detected_via") = channel
        saveCase(tenant, c)
        audit(tenant, c, channel)
        counts(c("status").str) = counts.getOrElse(c("status").str, 0) + 1
        println(f"  ${c("payment_ref").str.take(38)}%-38s ${c("rail").str}%-6s ${Explain.money(c("amount_cents").num.toLong, c("currency").str)}%18s  " +
          f"${c("exception_type").str}%-14s conf ${c("confidence").num}%.2f  -> ${c("status").str}")
    if again > 0 then println(s"  $again payment(s) already detected from another source (counted once)")
    try PaymentRequests.refreshAll(tenant) catch case e: Exception => println(s"  ! payment requests not refreshed: ${e.getMessage}")
    println("summary: " + (if counts.isEmpty then "nothing new" else counts.map((k, v) => s"$k $v").mkString(", ")))

  /** One audit record per decision: what was matched, how sure, the rule that applied, and what happened. */
  private def audit(tenant: String, c: ujson.Obj, channel: String): Unit =
    val m = c("match")
    val action = c("status").str match
      case "posted" => "cash.posted"
      case "awaiting_approval" => "cash.held_for_approval"
      case "suggested" => "cash.suggested"
      case "shadow" => "cash.shadow"
      case _ => "cash.needs_review"
    Audit.log(tenant, s"agent:$agentId", action, c("payment_ref").str, ujson.Obj(
      "case_id" -> c("case_id"), "run_id" -> c("run_id"), "channel" -> channel, "customer_id" -> c.obj.getOrElse("customer_id", ujson.Null),
      "amount_cents" -> c("amount_cents"), "currency" -> c("currency"), "exception_type" -> c("exception_type"), "confidence" -> c("confidence"),
      "decision" -> c.obj.getOrElse("decision", ujson.Null),
      "controls" -> c.obj.getOrElse("controls", ujson.Null),
      "memory_read" -> c.obj.getOrElse("memory_read", ujson.Arr()),
      "applications" -> ujson.Arr.from(m.obj.get("applications").map(_.arr.toList).getOrElse(Nil).map(a =>
        ujson.Obj("invoice_id" -> a("invoice_id"), "applied_cents" -> a.obj.getOrElse("applied_cents", ujson.Null)))),
      "notes" -> m.obj.getOrElse("notes", ujson.Arr())))

  /** A person confirms a suggested match (auto mode off, or a review they agree with). Large amounts still stop at the
    * gateway for a named approver. */
  def confirm(caseId: String, person: String): Unit =
    val row = Db.use(db => Db.rows(db,
      "SELECT tenant_id, payment_ref, customer_id, currency, amount_cents, rail, source_format, match::text, status, exception_type, confidence FROM cases WHERE case_id=?", caseId) { r =>
      (r.getString(1), ujson.Obj("case_id" -> caseId, "run_id" -> newRun(), "payment_ref" -> r.getString(2), "customer_id" -> Option(r.getString(3)).map(ujson.Str(_)).getOrElse(ujson.Null),
        "currency" -> r.getString(4), "amount_cents" -> r.getLong(5), "rail" -> r.getString(6), "source_format" -> r.getString(7),
        "match" -> ujson.read(r.getString(8)), "exception_type" -> r.getString(10), "confidence" -> r.getDouble(11)), r.getString(9))
    }).headOption
    val (tenant, c, status) = row.getOrElse(sys.error(s"no case $caseId"))
    if status != "suggested" then sys.error(s"$caseId is $status: only suggested matches are confirmed here")
    if c("match")("applications").arr.isEmpty then sys.error(s"$caseId has nothing to apply")
    val mcp = Mcp(agentId, c("run_id").str, tenant)
    c("status") = post(mcp, tenant, c)
    c("explanation") = Explain.explain(c, tenant)
    c("detected_via") = ujson.Null
    saveCase(tenant, c)
    Audit.log(tenant, person, "cash.confirmed", c("payment_ref").str, ujson.Obj("case_id" -> caseId, "result" -> c("status"),
      "amount_cents" -> c("amount_cents"), "currency" -> c("currency"), "confidence" -> c("confidence")))
    println(s"$caseId confirmed by $person -> ${c("status").str}")

  def approve(caseId: String, approver: String): Unit = Db.use { db =>
    val row = Db.rows(db, "SELECT currency, amount_cents, match::text, status FROM cases WHERE case_id=?", caseId)(r => (r.getString(1), r.getLong(2), ujson.read(r.getString(3)), r.getString(4))).headOption
    val (ccy, amount, m, status) = row.getOrElse(sys.error(s"no case $caseId"))
    if status != "awaiting_approval" then sys.error(s"$caseId is $status, not awaiting approval")
    val token = s"apv-${UUID.randomUUID()}"
    // The token covers exactly the currency and amount being posted, nothing more.
    Db.exec(db, "INSERT INTO approvals(token, subject, currency, amount_cents, approver) VALUES (?,?,?,?,?)",
      token, caseId, ccy, amount - m("unapplied_cents").num.toLong, approver)
    val (tenant, ref) = Db.rows(db, "SELECT tenant_id, payment_ref FROM cases WHERE case_id=?", caseId)(r => (r.getString(1), r.getString(2))).head
    Audit.log(tenant, approver, "cash.approved", ref, ujson.Obj("case_id" -> caseId, "currency" -> ccy, "amount_cents" -> (amount - m("unapplied_cents").num.toLong)))
    println(s"$caseId approved by $approver")
  }

  def resume(tenant: String): Unit =
    val runId = newRun()
    val rows = Db.use(db => Db.rows(db,
      """SELECT c.case_id, c.payment_ref, c.customer_id, c.currency, c.amount_cents, c.rail, c.source_format, c.match::text, a.token
         FROM cases c JOIN approvals a ON a.subject = c.case_id WHERE c.tenant_id=? AND c.status='awaiting_approval'""", tenant) { r =>
      ujson.Obj("case_id" -> r.getString(1), "run_id" -> runId, "payment_ref" -> r.getString(2), "customer_id" -> r.getString(3), "currency" -> r.getString(4),
        "amount_cents" -> r.getLong(5), "rail" -> r.getString(6), "source_format" -> r.getString(7), "match" -> ujson.read(r.getString(8)), "token" -> r.getString(9))
    })
    if rows.isEmpty then { println("nothing to resume"); return }
    val mcp = Mcp(agentId, runId, tenant)
    for c <- rows do
      val token = c.value.remove("token").get.str
      c("exception_type") = c("match")("exception_type"); c("confidence") = c("match")("confidence")
      c("status") = post(mcp, tenant, c, Some(token))
      c("explanation") = Explain.explain(c, tenant)
      saveCase(tenant, c)
      Audit.log(tenant, s"agent:$agentId", if c("status").str == "posted" then "cash.posted_after_approval" else "cash.resume_failed", c("payment_ref").str,
        ujson.Obj("case_id" -> c("case_id"), "result" -> c("status")))
      println(s"  ${c("payment_ref").str} resumed with approval -> ${c("status").str}")
