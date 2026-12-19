package i2c.agents

import i2c.api.*
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.UUID

/** Payment requests: ask a customer to pay an invoice in every way that is open to them, then follow the money until
  * it is in our bank.
  *
  *   create   route_options (sanctions regimes, screening, rails) -> build_payment_request (UPI QR, virtual account,
  *            bank transfer, SEPA, SWIFT, rupee vostro, card and local collection through connected processors).
  *            A prohibited route refuses the request; one that needs review waits for a named person in compliance.
  *   events   processor webhooks (Razorpay, Stripe, Cashfree, PayU, Adyen, PayPal): captured -> the invoice is posted
  *            through the gateway (approval limits apply); failed and refunded are recorded; settled -> the payout and
  *            its fees, matched to the bank credit when the statement shows it.
  *   direct   UPI, virtual account and bank transfers arrive through payment detection and cash application as before;
  *            the request follows the invoice.
  *   manual   a cheque, cash or a transfer seen elsewhere settles the invoice by a named person.
  *
  * Payment status (open, partially paid, paid) follows the invoice; settlement status (pending at the processor,
  * settled by the processor, in our bank) follows the money. Every step goes to the audit trail. */
object PaymentRequests:
  val agentId = "payment-requests"
  private def newRun() = s"pr-${UUID.randomUUID().toString.take(8)}"

  // ---------- schema ----------
  @volatile private var migrated = false
  def migrate(): Unit = if !migrated then synchronized {
    if !migrated then
      Schema.migrate()
      Db.use { db =>
        val st = db.createStatement()
        try st.execute("""
          CREATE TABLE IF NOT EXISTS payment_requests (
            request_id       text PRIMARY KEY,
            tenant_id        text NOT NULL,
            invoice_id       text NOT NULL,
            customer_id      text NOT NULL,
            currency         text NOT NULL,
            amount_cents     bigint NOT NULL CHECK (amount_cents > 0),
            status           text NOT NULL,       -- compliance_review | open | partially_paid | paid | expired | cancelled | refunded
            settlement_status text NOT NULL DEFAULT 'none', -- none | pending | settled | in_bank
            verdict          text NOT NULL,       -- route_options verdict when created
            reference        text NOT NULL,
            token            text NOT NULL UNIQUE, -- the customer's pay page
            modes            jsonb NOT NULL,
            withheld         jsonb NOT NULL,
            route            jsonb NOT NULL,
            summary          text NOT NULL,
            created_by       text NOT NULL,
            created_at       timestamptz NOT NULL DEFAULT now(),
            expires_at       timestamptz NOT NULL,
            updated_at       timestamptz NOT NULL DEFAULT now());
          CREATE INDEX IF NOT EXISTS payment_requests_t ON payment_requests(tenant_id, created_at DESC);
          CREATE INDEX IF NOT EXISTS payment_requests_inv ON payment_requests(tenant_id, invoice_id);
          CREATE TABLE IF NOT EXISTS processor_payments (
            tenant_id      text NOT NULL,
            processor      text NOT NULL,
            payment_id     text NOT NULL,
            request_id     text,
            invoice_id     text,
            currency       text NOT NULL,
            amount_cents   bigint NOT NULL,
            fee_cents      bigint NOT NULL DEFAULT 0,
            tax_cents      bigint NOT NULL DEFAULT 0,
            method         text,
            utr            text,
            status         text NOT NULL,         -- captured | failed | refunded
            settlement_id  text,
            posting_status text NOT NULL DEFAULT 'not_posted', -- posted | awaiting_approval | needs_review | not_posted
            error          text,
            at             timestamptz NOT NULL DEFAULT now(),
            PRIMARY KEY (tenant_id, processor, payment_id));
          CREATE TABLE IF NOT EXISTS processor_settlements (
            tenant_id      text NOT NULL,
            processor      text NOT NULL,
            settlement_id  text NOT NULL,
            currency       text NOT NULL,
            net_cents      bigint NOT NULL,
            fee_cents      bigint NOT NULL DEFAULT 0,
            tax_cents      bigint NOT NULL DEFAULT 0,
            utr            text,
            status         text NOT NULL,         -- processed | in_bank
            payments       int NOT NULL DEFAULT 0,
            unallocated    boolean NOT NULL DEFAULT false,
            source         text NOT NULL,         -- webhook | bank_statement
            bank_ref       text,
            at             timestamptz NOT NULL DEFAULT now(),
            PRIMARY KEY (tenant_id, processor, settlement_id));
          CREATE INDEX IF NOT EXISTS processor_settlements_utr ON processor_settlements(tenant_id, utr);
          -- compliance sign-off for a counterparty whose route needs review or a license (e.g. vendor:V-123)
          CREATE TABLE IF NOT EXISTS route_clearances (
            id             bigserial PRIMARY KEY,
            tenant_id      text NOT NULL,
            subject        text NOT NULL,
            cleared_by     text NOT NULL,
            note           text NOT NULL,
            at             timestamptz NOT NULL DEFAULT now(),
            expires_at     timestamptz NOT NULL);
          CREATE INDEX IF NOT EXISTS route_clearances_s ON route_clearances(tenant_id, subject, expires_at);
        """)
        finally st.close()
        demoProcessors(db)
      }
      migrated = true
  }

  /** Seed calls this after the demo tenants exist (the API may have started before them). */
  def connectDemoProcessors(): Unit = { migrate(); Db.use(demoProcessors) }

  /** Demo processor connections for the seeded tenants (a webhook channel each, with its own secret). */
  private def demoProcessors(db: java.sql.Connection): Unit =
    val demo = List("acme-in" -> List("razorpay" -> "razorpay", "cashfree" -> "cashfree", "payu" -> "i2c"),
                    "acme-us" -> List("stripe" -> "stripe", "paypal" -> "i2c", "adyen" -> "i2c"))
    for (t, ps) <- demo do
      val exists = Db.rows(db, "SELECT 1 FROM tenants WHERE tenant_id=?", t)(_.getInt(1)).nonEmpty
      val have = Db.rows(db, "SELECT count(*) FROM intake_channels WHERE tenant_id=? AND kind='processor'", t)(_.getInt(1)).head
      if exists && have == 0 then
        for (p, sig) <- ps do
          Db.exec(db, "INSERT INTO intake_channels(tenant_id, channel_id, kind, profile, signature, secret, created_by) VALUES (?,?,?,?,?,?,?) ON CONFLICT DO NOTHING",
            t, s"pg-$p", "processor", p, sig, Intake.newSecret(), "system:seed")

  // ---------- helpers ----------
  private def rows[T](sql: String, params: Any*)(f: java.sql.ResultSet => T): List[T] = Db.use(c => Db.rows(c, sql, params*)(f))
  private def o(v: ujson.Value, k: String): Option[String] = v.obj.get(k).flatMap(_.strOpt)
  private def strs(v: ujson.Value, k: String): List[String] = v.obj.get(k).map(_.arr.toList.map(_.str)).getOrElse(Nil)
  private def jopt(s: Option[String]): ujson.Value = s.map(ujson.Str(_)).getOrElse(ujson.Null)

  def routeQueryJson(q: RouteQuery, processors: List[String] = Nil): ujson.Obj =
    ujson.Obj("from_country" -> q.fromCountry.trim.toUpperCase, "to_country" -> q.toCountry.trim.toUpperCase, "currency" -> q.currency.trim.toUpperCase,
      "amount_cents" -> q.amountCents, "direction" -> q.direction, "counterparty_name" -> jopt(q.counterpartyName.filter(_.trim.nonEmpty)),
      "counterparty_bank_id" -> jopt(q.counterpartyBankId.filter(_.trim.nonEmpty)), "counterparty_region" -> jopt(q.counterpartyRegion.filter(_.trim.nonEmpty)),
      "purpose" -> jopt(q.purpose.filter(_.trim.nonEmpty)), "license_ref" -> jopt(q.licenseRef.filter(_.trim.nonEmpty)),
      "processors" -> ujson.Arr.from(processors.map(ujson.Str(_))))

  def routeAnswer(r: ujson.Value): RouteAnswer = RouteAnswer(
    r("verdict").str, r("summary").str, r("from_country").str, r("to_country").str, r("currency").str, r("amount_cents").num.toLong,
    r("regimes").arr.toList.map(f => RegimeView(f("regime").str, f("name").str, f("applies_because").str, f("status").str, f("finding").str, f("source").str)),
    r("screening").arr.toList.map(h => ScreeningView(h("field").str, h("value").str, h("listed_as").str, h("regimes").arr.toList.map(_.str), h("applies").bool)),
    r("routes").arr.toList.map(x => RouteView(x("rail").str, x("name").str, x("kind").str, x("status").str, x("settlement").str, x("cost").str,
      x("reasons").arr.toList.map(_.str), x("processors").arr.toList.map(_.str))),
    o(r, "recommended"), strs(r, "requirements"), strs(r, "notes"), r("rules_as_of").str, r("disclaimer").str)

  def modeView(m: ujson.Value): PayModeView = PayModeView(m("mode").str, m("title").str, strs(m, "rails"), m("status").str, m("settlement").str,
    m("instructions").arr.toList.map(i => PayInstruction(i("label").str, i("value").str)), o(m, "link"), o(m, "qr_svg"), o(m, "processor"), strs(m, "notes"))

  /** Route options for any payment (the console's route checker, `i2c route`, AP vendor checks). */
  def routes(tenant: String, q: RouteQuery, agent: String = agentId): RouteAnswer =
    CollectRules.checkRoute(q) match
      case Nil => routeAnswer(Mcp(agent, newRun(), tenant).call("payments", "route_options", routeQueryJson(q)))
      case errs => throw ToolError("invalid_route_query", errs.mkString(" "))

  def connectedProcessors(tenant: String): List[(String, String)] =
    migrate()
    rows("SELECT profile, channel_id FROM intake_channels WHERE tenant_id=? AND kind='processor' AND enabled ORDER BY channel_id", tenant)(r => (r.getString(1), r.getString(2)))

  // ---------- create ----------
  def create(tenant: String, r: NewPaymentRequest): CreatedRequest =
    migrate()
    CollectRules.checkNew(r) match
      case Nil => ()
      case errs => throw ToolError("invalid_request", errs.mkString(" "))
    val by = r.by.trim
    val (inv, cust, ccy, open, custName, custCountry) = rows(
      """SELECT i.invoice_id, i.customer_id, i.currency, i.open_cents, c.name, c.country FROM invoices i JOIN customers c USING (customer_id)
         WHERE i.tenant_id=? AND i.invoice_id=?""", tenant, r.invoiceId.trim)(x => (x.getString(1), x.getString(2), x.getString(3), x.getLong(4), x.getString(5), x.getString(6)))
      .headOption.getOrElse(throw ToolError("unknown_invoice", s"no invoice ${r.invoiceId} for $tenant"))
    if open <= 0 then throw ToolError("already_paid", s"$inv has nothing open")
    val live = rows("SELECT request_id FROM payment_requests WHERE tenant_id=? AND invoice_id=? AND status IN ('open','partially_paid','compliance_review') AND expires_at > now()", tenant, inv)(_.getString(1))
    if live.nonEmpty then throw ToolError("request_exists", s"$inv already has an open request ${live.head}; cancel it first")
    val (tName, tCountry, tVpa) = rows("SELECT name, country, upi_vpa FROM tenants WHERE tenant_id=?", tenant)(x => (x.getString(1), x.getString(2), Option(x.getString(3)))).head
    val accounts = rows("SELECT bank_name, account_no, bank_id, currency FROM tenant_bank_accounts WHERE tenant_id=? ORDER BY is_default_for_payments DESC, account_id", tenant)(x =>
      ujson.Obj("bank_name" -> x.getString(1), "account_no" -> x.getString(2), "bank_id" -> x.getString(3), "currency" -> x.getString(4)))
    val va = rows("SELECT value FROM payer_ids WHERE tenant_id=? AND customer_id=? AND kind='virtual_account' LIMIT 1", tenant, cust)(_.getString(1)).headOption
    val vaIfsc = accounts.find(a => a("currency").str == "INR").map(_("bank_id").str)
    val processors = connectedProcessors(tenant).map(_._1)
    val requestId = s"PR-${tenant.toUpperCase.filter(_.isLetterOrDigit).take(6)}-${UUID.randomUUID().toString.take(8).toUpperCase}"
    val token = { val b = new Array[Byte](18); java.security.SecureRandom().nextBytes(b); java.util.HexFormat.of().formatHex(b) }
    val payPath = s"/pay/$tenant/$token"
    val mcp = Mcp(agentId, newRun(), tenant)
    val q = RouteQuery(custCountry, tCountry, ccy, open, "collect", Some(custName), None, None, r.purpose, r.licenseRef)
    val route = mcp.call("payments", "route_options", routeQueryJson(q, processors))
    val verdict = route("verdict").str
    if verdict == "prohibited" then
      Audit.log(tenant, by, "request.refused", inv, ujson.Obj("invoice_id" -> inv, "customer_id" -> cust, "verdict" -> verdict, "summary" -> route("summary"),
        "from" -> custCountry, "to" -> tCountry, "currency" -> ccy, "amount_cents" -> open))
      throw ToolError("route_prohibited", route("summary").str)
    val built = mcp.call("payments", "build_payment_request", ujson.Obj(
      "request_id" -> requestId, "invoice_id" -> inv, "currency" -> ccy, "amount_cents" -> open, "payee_name" -> tName, "payee_country" -> tCountry,
      "payee_vpa" -> jopt(tVpa), "payer_name" -> custName, "payer_country" -> custCountry, "accounts" -> ujson.Arr.from(accounts),
      "virtual_account" -> (va.zip(vaIfsc).map((n, ifsc) => ujson.Obj("bank_name" -> "Virtual account", "account_no" -> n, "bank_id" -> ifsc, "currency" -> "INR")).getOrElse(ujson.Null): ujson.Value),
      "processors" -> ujson.Arr.from(processors.map(ujson.Str(_))), "pay_url" -> payPath, "route" -> route, "modes" -> ujson.Arr.from(r.modes.map(ujson.Str(_)))))
    if built("modes").arr.isEmpty then
      Audit.log(tenant, by, "request.refused", inv, ujson.Obj("invoice_id" -> inv, "reason" -> "no mode is open", "withheld" -> built("withheld")))
      throw ToolError("no_open_mode", "no way to pay is open for this customer: " + built("withheld").arr.map(w => s"${w("label").str}: ${w("value").str}").mkString("; "))
    val status = if verdict == "available" then "open" else "compliance_review"
    val days = r.expiresInDays.getOrElse(15)
    Db.use(db => Db.exec(db,
      """INSERT INTO payment_requests(request_id, tenant_id, invoice_id, customer_id, currency, amount_cents, status, verdict, reference, token, modes,
           withheld, route, summary, created_by, expires_at) VALUES (?,?,?,?,?,?,?,?,?,?,?::jsonb,?::jsonb,?::jsonb,?,?, now() + make_interval(days => ?))""",
      requestId, tenant, inv, cust, ccy, open, status, verdict, built("reference").str, token, built("modes").render(), built("withheld").render(),
      route.render(), route("summary").str, by, days))
    val modes = built("modes").arr.toList.map(m => m("mode").str + m.obj.get("processor").flatMap(_.strOpt).map(p => s":$p").getOrElse(""))
    Audit.log(tenant, by, "request.created", requestId, ujson.Obj("invoice_id" -> inv, "customer_id" -> cust, "currency" -> ccy, "amount_cents" -> open,
      "verdict" -> verdict, "status" -> status, "modes" -> ujson.Arr.from(modes.map(ujson.Str(_))), "withheld" -> built("withheld"), "expires_in_days" -> days,
      "route" -> ujson.Obj("from" -> custCountry, "to" -> tCountry, "recommended" -> route("recommended"))))
    CreatedRequest(requestId, status, verdict, route("summary").str, payPath, modes)

  /** Compliance clears a request that needed review (or a license). The person and their note go to the audit trail. */
  def clear(tenant: String, requestId: String, a: RequestAction): Unit =
    migrate()
    if a.by.trim.length < 2 then throw ToolError("name_required", "say who in compliance is clearing it")
    if a.note.forall(_.trim.length < 5) then throw ToolError("note_required", "say what was checked (screening result, license number, purpose)")
    val st = status(tenant, requestId)
    if st != "compliance_review" then throw ToolError("not_in_review", s"$requestId is $st")
    Db.use(db => Db.exec(db, "UPDATE payment_requests SET status='open', updated_at=now() WHERE tenant_id=? AND request_id=?", tenant, requestId))
    Audit.log(tenant, a.by.trim, "request.compliance_cleared", requestId, ujson.Obj("note" -> a.note.get.trim), Some(ujson.Obj("status" -> st)), Some(ujson.Obj("status" -> "open")))

  /** Compliance signs off a counterparty (vendor:<id>) whose route needs review or a license, for `days` days.
    * A prohibited route can never be cleared: the AP check blocks it regardless. */
  def clearRoute(tenant: String, subject: String, by: String, note: String, days: Int = 90): Unit =
    migrate()
    if by.trim.length < 2 then throw ToolError("name_required", "say who in compliance is clearing it")
    if note.trim.length < 5 then throw ToolError("note_required", "say what was checked (screening result, license number, purpose)")
    if days < 1 || days > 365 then throw ToolError("invalid_days", "a clearance lasts 1 to 365 days")
    Db.use(db => Db.exec(db, "INSERT INTO route_clearances(tenant_id, subject, cleared_by, note, expires_at) VALUES (?,?,?,?, now() + make_interval(days => ?))",
      tenant, subject, by.trim, note.trim, days))
    Audit.log(tenant, by.trim, "route.cleared", subject, ujson.Obj("note" -> note.trim, "days" -> days))

  def clearance(tenant: String, subject: String): Option[String] =
    migrate()
    rows("SELECT cleared_by || ': ' || note FROM route_clearances WHERE tenant_id=? AND subject=? AND expires_at > now() ORDER BY at DESC LIMIT 1", tenant, subject)(_.getString(1)).headOption

  def cancel(tenant: String, requestId: String, a: RequestAction): Unit =
    migrate()
    if a.by.trim.length < 2 then throw ToolError("name_required", "say who is cancelling it")
    val st = status(tenant, requestId)
    if Set("paid", "cancelled", "refunded").contains(st) then throw ToolError("cannot_cancel", s"$requestId is $st")
    Db.use(db => Db.exec(db, "UPDATE payment_requests SET status='cancelled', updated_at=now() WHERE tenant_id=? AND request_id=?", tenant, requestId))
    Audit.log(tenant, a.by.trim, "request.cancelled", requestId, ujson.Obj("note" -> jopt(a.note)), Some(ujson.Obj("status" -> st)), Some(ujson.Obj("status" -> "cancelled")))

  private def status(tenant: String, requestId: String): String =
    rows("SELECT status FROM payment_requests WHERE tenant_id=? AND request_id=?", tenant, requestId)(_.getString(1)).headOption
      .getOrElse(throw ToolError("unknown_request", s"no payment request $requestId for $tenant"))

  // ---------- following the money ----------
  /** Recompute payment and settlement status from the ledger and the processor records. */
  def refresh(tenant: String, requestId: String): Unit =
    val r = rows("SELECT r.status, r.amount_cents, i.open_cents, r.expires_at < now(), r.invoice_id FROM payment_requests r JOIN invoices i USING (invoice_id) WHERE r.tenant_id=? AND r.request_id=?",
      tenant, requestId)(x => (x.getString(1), x.getLong(2), x.getLong(3), x.getBoolean(4), x.getString(5))).headOption
    r.foreach { (st, amount, open, expired, inv) =>
      val paid = (amount - open).max(0L).min(amount)
      val pps = rows("SELECT p.status, p.settlement_id, s.status FROM processor_payments p LEFT JOIN processor_settlements s ON s.tenant_id=p.tenant_id AND s.processor=p.processor AND s.settlement_id=p.settlement_id WHERE p.tenant_id=? AND p.request_id=?",
        tenant, requestId)(x => (x.getString(1), Option(x.getString(2)), Option(x.getString(3))))
      val captured = pps.filter(_._1 == "captured")
      val refunded = pps.exists(_._1 == "refunded")
      val newStatus =
        if Set("cancelled").contains(st) then st
        else if refunded && captured.isEmpty then "refunded"
        else if open == 0 then "paid"
        else if paid > 0 then "partially_paid"
        else if st == "compliance_review" then st
        else if expired then "expired"
        else "open"
      val settlement =
        if captured.isEmpty then (if paid > 0 then "in_bank" else "none") // paid straight into our bank (UPI, VA, transfer) or not paid
        else if captured.exists(_._2.isEmpty) then "pending"
        else if captured.forall(_._3.contains("in_bank")) then "in_bank"
        else "settled"
      val before = rows("SELECT status, settlement_status FROM payment_requests WHERE tenant_id=? AND request_id=?", tenant, requestId)(x => (x.getString(1), x.getString(2))).head
      if before != (newStatus, settlement) then
        Db.use(db => Db.exec(db, "UPDATE payment_requests SET status=?, settlement_status=?, updated_at=now() WHERE tenant_id=? AND request_id=?", newStatus, settlement, tenant, requestId))
        Audit.log(tenant, "system:payment-requests", "request.status", requestId, ujson.Obj("invoice_id" -> inv, "paid_cents" -> paid, "open_cents" -> open),
          Some(ujson.Obj("status" -> before._1, "settlement" -> before._2)), Some(ujson.Obj("status" -> newStatus, "settlement" -> settlement)))
    }

  def refreshAll(tenant: String): Unit =
    migrate()
    rows("SELECT request_id FROM payment_requests WHERE tenant_id=? AND status NOT IN ('cancelled')", tenant)(_.getString(1)).foreach(refresh(tenant, _))

  /** One processor webhook, already signature-checked: parse it and act on each event. Returns a line per event. */
  def onProcessorWebhook(tenant: String, processor: String, body: String, actor: String): List[String] =
    migrate()
    val mcp = Mcp(agentId, newRun(), tenant)
    val parsed = mcp.call("payments", "parse_processor_event", ujson.Obj("processor" -> processor, "content" -> body))
    val out = parsed("events").arr.toList.map(e => handle(mcp, tenant, processor, e, actor))
    out ++ parsed("ignored").arr.toList.map(i => s"ignored ${i.str}")

  private def handle(mcp: Mcp, tenant: String, processor: String, e: ujson.Value, actor: String): String =
    val kind = e("kind").str
    val id = e("id").str
    val ccy = e("currency").str
    val amount = e("amount_cents").num.toLong
    val req = o(e, "request_ref").flatMap(ref => rows("SELECT request_id, invoice_id, currency FROM payment_requests WHERE tenant_id=? AND (request_id=? OR reference=? OR invoice_id=?) ORDER BY created_at DESC LIMIT 1",
      tenant, ref, ref, ref)(x => (x.getString(1), x.getString(2), x.getString(3))).headOption)
    kind match
      case "captured" =>
        val known = rows("SELECT status FROM processor_payments WHERE tenant_id=? AND processor=? AND payment_id=?", tenant, processor, id)(_.getString(1)).headOption
        if known.contains("captured") then return s"$processor $id already captured (no change)"
        Db.use(db => Db.exec(db,
          """INSERT INTO processor_payments(tenant_id, processor, payment_id, request_id, invoice_id, currency, amount_cents, fee_cents, tax_cents, method, utr, status)
             VALUES (?,?,?,?,?,?,?,?,?,?,?, 'captured') ON CONFLICT (tenant_id, processor, payment_id) DO UPDATE SET status='captured', amount_cents=EXCLUDED.amount_cents,
             fee_cents=EXCLUDED.fee_cents, tax_cents=EXCLUDED.tax_cents, utr=coalesce(EXCLUDED.utr, processor_payments.utr), at=now()""",
          tenant, processor, id, req.map(_._1), req.map(_._2), ccy, amount, e("fee_cents").num.toLong, e("tax_cents").num.toLong, o(e, "method"), o(e, "utr")))
        Audit.log(tenant, actor, "processor.captured", req.map(_._1).getOrElse(id), ujson.Obj("processor" -> processor, "payment_id" -> id, "amount_cents" -> amount,
          "currency" -> ccy, "method" -> jopt(o(e, "method")), "utr" -> jopt(o(e, "utr")), "request_ref" -> jopt(o(e, "request_ref"))))
        val posting = req match
          case None => "needs_review"
          case Some((rid, inv, rccy)) if rccy != ccy => "needs_review"
          case Some((rid, inv, _)) => postToInvoice(mcp, tenant, processor, id, rid, inv, ccy, amount, o(e, "method"))
        Db.use(db => Db.exec(db, "UPDATE processor_payments SET posting_status=?, error=? WHERE tenant_id=? AND processor=? AND payment_id=?", posting,
          if req.isEmpty then "no payment request matches its reference" else null, tenant, processor, id))
        req.foreach(x => refresh(tenant, x._1))
        s"$processor $id captured ${Explain.money(amount, ccy)} -> ${req.map(_._2).getOrElse("no request")} $posting"
      case "failed" =>
        Db.use(db => Db.exec(db,
          """INSERT INTO processor_payments(tenant_id, processor, payment_id, request_id, invoice_id, currency, amount_cents, method, status, error)
             VALUES (?,?,?,?,?,?,?,?, 'failed', ?) ON CONFLICT (tenant_id, processor, payment_id) DO NOTHING""",
          tenant, processor, id, req.map(_._1), req.map(_._2), ccy, amount, o(e, "method"), o(e, "error")))
        Audit.log(tenant, actor, "processor.failed", req.map(_._1).getOrElse(id), ujson.Obj("processor" -> processor, "payment_id" -> id, "error" -> jopt(o(e, "error"))))
        s"$processor $id failed: ${o(e, "error").getOrElse("no reason given")} (the request stays open)"
      case "refunded" =>
        val pid = o(e, "payment_id").getOrElse(id)
        Db.use(db => Db.exec(db, "UPDATE processor_payments SET status='refunded', error=? WHERE tenant_id=? AND processor=? AND payment_id=?",
          s"refund $id of ${Explain.money(amount, ccy)}", tenant, processor, pid))
        Audit.log(tenant, actor, "processor.refunded", req.map(_._1).getOrElse(pid), ujson.Obj("processor" -> processor, "refund_id" -> id, "payment_id" -> pid,
          "amount_cents" -> amount, "next" -> "issue a credit note to reverse the posting"))
        req.foreach(x => refresh(tenant, x._1))
        s"$processor refund $id for $pid: ${Explain.money(amount, ccy)} (reverse the posting with a credit note)"
      case "settled" => settle(tenant, processor, id, ccy, amount, e("fee_cents").num.toLong, e("tax_cents").num.toLong, o(e, "utr"), strs(e, "payment_ids"), "webhook", actor)
      case other => s"ignored $other"

  /** Post a captured processor payment to its invoice as a receipt (a case), through the gateway. Overpayments stay unapplied. */
  private def postToInvoice(mcp: Mcp, tenant: String, processor: String, paymentId: String, requestId: String, inv: String, ccy: String,
                            amount: Long, method: Option[String]): String =
    val (open, cust) = rows("SELECT open_cents, customer_id FROM invoices WHERE tenant_id=? AND invoice_id=?", tenant, inv)(x => (x.getLong(1), x.getString(2))).head
    val applied = amount.min(open)
    val ref = s"$processor:$paymentId"
    val notes = ujson.Arr(s"paid through payment request $requestId via $processor${method.map(m => s" ($m)").getOrElse("")}")
    if amount > open then notes.arr += ujson.Str(s"${Explain.money(amount - open, ccy)} more than the open balance: left unapplied")
    val m = ujson.Obj("applications" -> (if applied > 0 then ujson.Arr(ujson.Obj("invoice_id" -> inv, "applied_cents" -> applied, "deduction_cents" -> 0,
        "reason_code" -> ujson.Null, "match_method" -> "payment_request", "adjustments" -> ujson.Arr(), "bank_charges_cents" -> 0)) else ujson.Arr()),
      "exception_type" -> (if applied == amount then "clean" else "overpayment"), "unapplied_cents" -> (amount - applied), "deduction_total_cents" -> 0,
      "confidence" -> 1.0, "notes" -> notes)
    val c = ujson.Obj("case_id" -> s"CASE-$tenant-$ref".take(120), "run_id" -> newRun(), "payment_ref" -> ref, "customer_id" -> cust, "currency" -> ccy,
      "amount_cents" -> amount, "rail" -> method.map(_.toUpperCase).getOrElse("CARD"), "source_format" -> s"processor:$processor",
      "exception_type" -> m("exception_type"), "confidence" -> 1.0, "match" -> m, "status" -> "needs_review", "detected_via" -> s"processor:$processor")
    val policy=Policy.get(tenant)
    if Memory.approved(tenant,cust).exists(f=>f.key=="strategic_account" && f.value=="true") then
      policy("strategic_accounts").arr += ujson.Str(cust)
    val outcome = Trust.evaluate(tenant,policy,Settings.get(tenant),cust,
      ujson.Obj("amount_cents" -> amount,"currency" -> ccy,"bank_ref" -> ref,"processor" -> processor),m,
      Seq(ujson.Obj("invoice_id" -> inv,"open_cents" -> open)),Nil,Trust.history(tenant,cust,ccy))
    c("controls") = outcome.json
    c("sampled") = outcome.sampled
    c("status") = outcome.action match
      case "post" | "hold" =>
        try
          val held = outcome.action=="hold"
          val result = CashApp.post(mcp,tenant,c,dryRunOnly=held)
          if held then "awaiting_approval" else result
        catch case e: ToolError => { notes.arr += ujson.Str(s"posting refused: ${e.code}"); "needs_review" }
      case "shadow" => "shadow"
      case "suggest" => "suggested"
      case _ => "needs_review"
    c("explanation") = Explain.template(c)
    CashApp.saveCase(tenant, c)
    Audit.log(tenant, s"agent:$agentId", c("status").str match { case "shadow" => "cash.shadow"; case "posted" => "cash.posted"; case "awaiting_approval" => "cash.held_for_approval"; case _ => "cash.needs_review" },
      ref, ujson.Obj("case_id" -> c("case_id"), "request_id" -> requestId, "invoice_id" -> inv, "applied_cents" -> applied, "amount_cents" -> amount, "currency" -> ccy))
    c("status").str match
      case "shadow" => "shadow"
      case "posted" => "posted"
      case "awaiting_approval" => "awaiting_approval"
      case _ => "needs_review"

  /** A processor payout. Allocates it to the payments it covers (listed by the processor, or the oldest unsettled ones
    * whose net adds up exactly), and marks it in_bank at once if our bank statement already shows its UTR. */
  def settle(tenant: String, processor: String, settlementId: String, ccy: String, net: Long, fee: Long, tax: Long, utr: Option[String],
             paymentIds: List[String], source: String, actor: String): String =
    migrate()
    val exists = rows("SELECT 1 FROM processor_settlements WHERE tenant_id=? AND processor=? AND settlement_id=?", tenant, processor, settlementId)(_.getInt(1)).nonEmpty
    if exists then return s"$processor settlement $settlementId already recorded"
    val unsettled = rows("SELECT payment_id, amount_cents, fee_cents, tax_cents FROM processor_payments WHERE tenant_id=? AND processor=? AND status='captured' AND settlement_id IS NULL AND currency=? ORDER BY at, payment_id",
      tenant, processor, ccy)(x => (x.getString(1), x.getLong(2), x.getLong(3), x.getLong(4)))
    val chosen: List[String] =
      if paymentIds.nonEmpty then paymentIds.filter(p => unsettled.exists(_._1 == p))
      else
        // the oldest payments whose amount less fees adds up to the payout (fees from the payout spread if the payments carry none)
        val prefix = unsettled.inits.toList.reverse.find { ps => ps.nonEmpty && {
          val gross = ps.map(_._2).sum
          val ownFees = ps.map(p => p._3 + p._4).sum
          gross - ownFees == net || gross - fee - tax == net
        } }
        prefix.getOrElse(Nil).map(_._1)
    val unallocated = chosen.isEmpty
    val inBank = utr.flatMap(u => bankCredit(tenant, u, ccy, net))
    Db.use { db =>
      Db.exec(db, """INSERT INTO processor_settlements(tenant_id, processor, settlement_id, currency, net_cents, fee_cents, tax_cents, utr, status, payments, unallocated, source, bank_ref)
                     VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)""", tenant, processor, settlementId, ccy, net, fee, tax, utr, if inBank.isDefined then "in_bank" else "processed",
        chosen.size, unallocated, source, inBank)
      chosen.foreach(p => Db.exec(db, "UPDATE processor_payments SET settlement_id=? WHERE tenant_id=? AND processor=? AND payment_id=?", settlementId, tenant, processor, p))
    }
    Audit.log(tenant, actor, "processor.settled", settlementId, ujson.Obj("processor" -> processor, "net_cents" -> net, "fee_cents" -> fee, "tax_cents" -> tax,
      "currency" -> ccy, "utr" -> jopt(utr), "payments" -> ujson.Arr.from(chosen.map(ujson.Str(_))), "unallocated" -> unallocated, "in_bank" -> inBank.isDefined))
    rows(s"SELECT DISTINCT request_id FROM processor_payments WHERE tenant_id=? AND settlement_id=? AND request_id IS NOT NULL", tenant, settlementId)(_.getString(1)).foreach(refresh(tenant, _))
    s"$processor settlement $settlementId: ${Explain.money(net, ccy)} net of ${Explain.money(fee + tax, ccy)} fees, ${chosen.size} payment(s)" +
      (if unallocated then " (could not tell which payments: needs the settlement report)" else "") + (if inBank.isDefined then ", already on the bank statement" else ", waiting for the bank credit")

  /** A detected bank credit with this UTR (statement or bank API), if there is one. */
  private def bankCredit(tenant: String, utr: String, ccy: String, net: Long): Option[String] =
    val u = utr.trim.toUpperCase
    rows("SELECT payment_ref FROM payment_keys WHERE tenant_id=? AND (key=? OR key=?) LIMIT 1", tenant, s"utr:$u|$ccy|$net", s"ref:$u|$ccy|$net")(_.getString(1)).headOption

  /** Called by cash application for each bank credit before it is matched to invoices: a processor payout is not a
    * customer payment. Returns true when the credit is a payout (it is then recorded, not cash-applied). */
  def claimBankCredit(tenant: String, item: ujson.Value): Boolean =
    migrate()
    val ccy = item("currency").str
    val amount = item("amount_cents").num.toLong
    val refs = (List(o(item, "utr"), Some(item("bank_ref").str)).flatten.map(_.trim.toUpperCase)).distinct
    val byUtr = refs.flatMap(r => rows("SELECT processor, settlement_id, status FROM processor_settlements WHERE tenant_id=? AND upper(utr)=? AND currency=? AND net_cents=?",
      tenant, r, ccy, amount)(x => (x.getString(1), x.getString(2), x.getString(3)))).headOption
    byUtr match
      case Some((p, sid, st)) =>
        if st != "in_bank" then
          Db.use(db => Db.exec(db, "UPDATE processor_settlements SET status='in_bank', bank_ref=? WHERE tenant_id=? AND processor=? AND settlement_id=?", item("bank_ref").str, tenant, p, sid))
          Audit.log(tenant, "system:payment-requests", "settlement.in_bank", sid, ujson.Obj("processor" -> p, "bank_ref" -> item("bank_ref"), "amount_cents" -> amount, "currency" -> ccy))
          rows("SELECT DISTINCT request_id FROM processor_payments WHERE tenant_id=? AND settlement_id=? AND request_id IS NOT NULL", tenant, sid)(_.getString(1)).foreach(refresh(tenant, _))
          println(s"  ${item("bank_ref").str.take(38)}: payout $sid from $p, now in the bank (not a customer payment)")
        true
      case None =>
        // A payout we have no settlement event for: recognise the processor by name, for connected processors only.
        val text = (List(o(item, "counterparty_name"), o(item, "narrative")).flatten.mkString(" ")).toUpperCase
        val names = Map("razorpay" -> "RAZORPAY", "cashfree" -> "CASHFREE", "payu" -> "PAYU", "stripe" -> "STRIPE", "adyen" -> "ADYEN", "paypal" -> "PAYPAL",
          "wise" -> "WISE", "airwallex" -> "AIRWALLEX")
        connectedProcessors(tenant).map(_._1).find(p => names.get(p).exists(text.contains)) match
          case Some(p) =>
            val sid = s"BANK-${item("bank_ref").str}".take(80)
            settle(tenant, p, sid, ccy, amount, 0, 0, Some(item("bank_ref").str), Nil, "bank_statement", "system:payment-requests")
            Db.use(db => Db.exec(db, "UPDATE processor_settlements SET status='in_bank', bank_ref=? WHERE tenant_id=? AND processor=? AND settlement_id=?", item("bank_ref").str, tenant, p, sid))
            println(s"  ${item("bank_ref").str.take(38)}: payout from $p seen on the statement (not a customer payment)")
            true
          case None => false

  // ---------- settle an invoice by hand ----------
  def settleManually(tenant: String, m: ManualSettlement): String =
    migrate()
    CollectRules.checkManual(m) match
      case Nil => ()
      case errs => throw ToolError("invalid_settlement", errs.mkString(" "))
    val (open, cust, ccy) = rows("SELECT open_cents, customer_id, currency FROM invoices WHERE tenant_id=? AND invoice_id=?", tenant, m.invoiceId)(x => (x.getLong(1), x.getString(2), x.getString(3)))
      .headOption.getOrElse(throw ToolError("unknown_invoice", s"no invoice ${m.invoiceId} for $tenant"))
    if m.amountCents > open then throw ToolError("exceeds_open_balance", s"${m.invoiceId} has ${Explain.money(open, ccy)} open")
    val ref = s"MANUAL-${m.method.toUpperCase}-${m.reference.trim.toUpperCase.filter(c => c.isLetterOrDigit || c == '-')}".take(80)
    val mt = ujson.Obj("applications" -> ujson.Arr(ujson.Obj("invoice_id" -> m.invoiceId, "applied_cents" -> m.amountCents, "deduction_cents" -> 0,
        "reason_code" -> ujson.Null, "match_method" -> "manual", "adjustments" -> ujson.Arr(), "bank_charges_cents" -> 0)),
      "exception_type" -> "clean", "unapplied_cents" -> 0, "deduction_total_cents" -> 0, "confidence" -> 1.0,
      "notes" -> ujson.Arr(s"settled by ${m.by.trim}: ${m.method.replace('_', ' ')} ${m.reference.trim}"))
    val c = ujson.Obj("case_id" -> s"CASE-$tenant-$ref".take(120), "run_id" -> newRun(), "payment_ref" -> ref, "customer_id" -> cust, "currency" -> ccy,
      "amount_cents" -> m.amountCents, "rail" -> m.method.toUpperCase, "source_format" -> "manual", "exception_type" -> "clean", "confidence" -> 1.0,
      "match" -> mt, "status" -> "needs_review", "detected_via" -> "manual")
    val mcp = Mcp(agentId, newRun(), tenant)
    c("status") = CashApp.post(mcp, tenant, c)
    c("explanation") = Explain.template(c)
    CashApp.saveCase(tenant, c)
    Audit.log(tenant, m.by.trim, "invoice.settled_manually", m.invoiceId, ujson.Obj("case_id" -> c("case_id"), "method" -> m.method, "reference" -> m.reference.trim,
      "amount_cents" -> m.amountCents, "currency" -> ccy, "result" -> c("status")))
    rows("SELECT request_id FROM payment_requests WHERE tenant_id=? AND invoice_id=?", tenant, m.invoiceId)(_.getString(1)).foreach(refresh(tenant, _))
    s"${m.invoiceId}: ${Explain.money(m.amountCents, ccy)} by ${m.method.replace('_', ' ')} ${m.reference.trim} -> ${c("status").str}"

  // ---------- demo: be the processor ----------
  /** Send a signed event the way the processor would, to our own webhook. captured/failed/refunded act on the request;
    * settled pays out every captured, unsettled payment of that processor less 2% + 18% GST (INR) or 2.9% (others);
    * bank_credit drops the payout's credit onto the bank (via the bank API channel) so it is seen in the bank. */
  def simulate(tenant: String, requestId: String, processor: String, kind: String, apiUrl: String): String =
    migrate()
    val (inv, ccy, amount) = rows("SELECT invoice_id, currency, amount_cents FROM payment_requests WHERE tenant_id=? AND request_id=?", tenant, requestId)(x =>
      (x.getString(1), x.getString(2), x.getLong(3))).headOption.getOrElse(throw ToolError("unknown_request", s"no payment request $requestId"))
    val (channel, scheme, secret) = rows("SELECT channel_id, signature, secret FROM intake_channels WHERE tenant_id=? AND kind='processor' AND profile=?", tenant, processor)(x =>
      (x.getString(1), x.getString(2), x.getString(3))).headOption.getOrElse(throw ToolError("not_connected", s"$processor is not connected for $tenant"))
    val rnd = scala.util.Random()
    def rid(p: String) = s"${p}_${rnd.alphanumeric.take(14).mkString}"
    val utr = f"${if ccy == "INR" then "HDFCR5" else "FED"}${java.time.LocalDate.now().toString.replace("-", "")}${10000000L + rnd.nextLong(89999999L)}%d"
    def event(k: String, id: String, amt: Long, fee: Long = 0, tax: Long = 0, paymentId: Option[String] = None, ids: List[String] = Nil, err: Option[String] = None) =
      ujson.Obj("processor" -> processor, "event" -> "", "kind" -> k, "id" -> id, "payment_id" -> jopt(paymentId), "request_ref" -> requestId,
        "amount_cents" -> amt, "currency" -> ccy, "method" -> (if ccy == "INR" then "upi" else "card"), "utr" -> (if k == "captured" || k == "settled" then ujson.Str(utr) else ujson.Null),
        "fee_cents" -> fee, "tax_cents" -> tax, "error" -> jopt(err), "payment_ids" -> ujson.Arr.from(ids.map(ujson.Str(_))))
    val ev = kind match
      case "captured" => event("captured", rid("pay"), rows("SELECT open_cents FROM invoices WHERE tenant_id=? AND invoice_id=?", tenant, inv)(_.getLong(1)).head.max(1L))
      case "failed" => event("failed", rid("pay"), amount, err = Some("Payment declined by the issuing bank"))
      case "refunded" =>
        val pid = rows("SELECT payment_id, amount_cents FROM processor_payments WHERE tenant_id=? AND request_id=? AND status='captured' ORDER BY at DESC LIMIT 1", tenant, requestId)(x => (x.getString(1), x.getLong(2)))
          .headOption.getOrElse(throw ToolError("nothing_to_refund", "no captured payment on this request"))
        event("refunded", rid("rfnd"), pid._2, paymentId = Some(pid._1))
      case "settled" =>
        val ps = rows("SELECT payment_id, amount_cents FROM processor_payments WHERE tenant_id=? AND processor=? AND status='captured' AND settlement_id IS NULL AND currency=?", tenant, processor, ccy)(x => (x.getString(1), x.getLong(2)))
        if ps.isEmpty then throw ToolError("nothing_to_settle", s"no captured, unsettled $processor payments")
        val gross = ps.map(_._2).sum
        val fee = if ccy == "INR" then gross * 2 / 100 else gross * 29 / 1000
        val tax = if ccy == "INR" then fee * 18 / 100 else 0L
        event("settled", rid("setl"), gross - fee - tax, fee, tax, ids = ps.map(_._1))
      case "bank_credit" =>
        val (sid, net, u) = rows("SELECT settlement_id, net_cents, utr FROM processor_settlements WHERE tenant_id=? AND processor=? AND status='processed' AND utr IS NOT NULL ORDER BY at DESC LIMIT 1", tenant, processor)(x =>
          (x.getString(1), x.getLong(2), x.getString(3))).headOption.getOrElse(throw ToolError("nothing_settled", s"no $processor payout waiting for the bank"))
        val bankChannel = rows("SELECT channel_id, secret, signature FROM intake_channels WHERE tenant_id=? AND kind='bank_api' AND profile='bank-api' LIMIT 1", tenant)(x => (x.getString(1), x.getString(2), x.getString(3)))
          .headOption.getOrElse(throw ToolError("no_bank_api", s"$tenant has no bank API channel to simulate the credit on"))
        val body = ujson.Obj("utr" -> u, "amount" -> BigDecimal(net, 2).toString, "currency" -> ccy, "creditDebitFlag" -> "C", "remitterName" -> s"${processor.toUpperCase} PAYOUT",
          "remitterAccount" -> "000000000000", "mode" -> "NEFT", "creditDate" -> java.time.LocalDate.now().toString, "narration" -> s"${processor.toUpperCase} SETTLEMENT $sid",
          "remitterReference" -> sid).render()
        return send(apiUrl, s"/api/intake/$tenant/${bankChannel._1}", bankChannel._3, bankChannel._2, body) + s" (bank credit for payout $sid)"
      case other => throw ToolError("invalid_kind", s"kind is captured, failed, refunded, settled or bank_credit, not $other")
    val sample = Mcp(agentId, newRun(), tenant).call("payments", "sample_processor_event", ujson.Obj("processor" -> processor, "event" -> ev))
    send(apiUrl, s"/api/collect/$tenant/$processor", scheme, secret, sample("content").str)

  private def send(apiUrl: String, path: String, scheme: String, secret: String, body: String): String =
    val bytes = body.getBytes(UTF_8)
    val req = HttpRequest.newBuilder(URI.create(apiUrl.stripSuffix("/") + path)).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(bytes))
    Intake.sign(scheme, secret, bytes, java.time.Instant.now().getEpochSecond).foreach((k, v) => req.header(k, v))
    val res = HttpClient.newHttpClient().send(req.build(), HttpResponse.BodyHandlers.ofString())
    s"sent to $path -> HTTP ${res.statusCode()} ${res.body().take(400)}"

  // ---------- reads ----------
  private val rowCols = """r.request_id, r.invoice_id, r.customer_id, c.name, r.currency, r.amount_cents, greatest(0, r.amount_cents - i.open_cents), r.status,
    r.settlement_status, r.verdict, r.modes::text, to_char(r.created_at, 'YYYY-MM-DD HH24:MI'), r.created_by, to_char(r.expires_at, 'YYYY-MM-DD'), r.token, r.tenant_id"""
  private val rowFrom = "FROM payment_requests r JOIN invoices i USING (invoice_id) JOIN customers c ON c.customer_id = r.customer_id"
  private def row(x: java.sql.ResultSet) = PaymentRequestRow(x.getString(1), x.getString(2), x.getString(3), x.getString(4), x.getString(5), x.getLong(6),
    x.getLong(7).min(x.getLong(6)), x.getString(8), x.getString(9), x.getString(10),
    ujson.read(x.getString(11)).arr.toList.map(m => m("mode").str + m.obj.get("processor").flatMap(_.strOpt).map(p => s":$p").getOrElse("")),
    x.getString(12), x.getString(13), x.getString(14), s"/pay/${x.getString(16)}/${x.getString(15)}")

  private val payCols = "processor, payment_id, request_id, invoice_id, method, currency, amount_cents, fee_cents, tax_cents, status, settlement_id, posting_status, utr, to_char(at, 'YYYY-MM-DD HH24:MI'), error"
  private def payRow(x: java.sql.ResultSet) = ProcessorPaymentRow(x.getString(1), x.getString(2), Option(x.getString(3)), Option(x.getString(4)), Option(x.getString(5)),
    x.getString(6), x.getLong(7), x.getLong(8), x.getLong(9), x.getString(10), Option(x.getString(11)), x.getString(12), Option(x.getString(13)), x.getString(14), Option(x.getString(15)))
  private val setCols = "processor, settlement_id, currency, net_cents, fee_cents, tax_cents, utr, status, payments, unallocated, source, to_char(at, 'YYYY-MM-DD HH24:MI'), bank_ref"
  private def setRow(x: java.sql.ResultSet) = SettlementRow(x.getString(1), x.getString(2), x.getString(3), x.getLong(4), x.getLong(5), x.getLong(6), Option(x.getString(7)),
    x.getString(8), x.getInt(9), x.getBoolean(10), x.getString(11), x.getString(12), Option(x.getString(13)))

  def overview(tenant: String, rulesProcessors: => List[ProcessorView]): CollectOverview =
    refreshAll(tenant)
    CollectOverview(
      rows(s"SELECT $rowCols $rowFrom WHERE r.tenant_id=? ORDER BY r.created_at DESC LIMIT 200", tenant)(row),
      rows("SELECT status, count(*)::int FROM payment_requests WHERE tenant_id=? GROUP BY 1 ORDER BY 1", tenant)(x => StatusCount(x.getString(1), x.getInt(2))),
      rows(s"SELECT $setCols FROM processor_settlements WHERE tenant_id=? ORDER BY at DESC LIMIT 100", tenant)(setRow),
      rows(s"SELECT $payCols FROM processor_payments WHERE tenant_id=? ORDER BY at DESC LIMIT 100", tenant)(payRow),
      rulesProcessors)

  def processors(tenant: String): List[ProcessorView] =
    val connected = connectedProcessors(tenant).toMap
    val list = Mcp(agentId, newRun(), tenant).call("payments", "list_processors", ujson.Obj())("processors").arr.toList
    list.map(p => ProcessorView(p("id").str, p("name").str, connected.contains(p("id").str), connected.get(p("id").str),
      connected.get(p("id").str).map(_ => s"/api/collect/$tenant/${p("id").str}"), strs(p, "merchant_countries"), strs(p, "methods"), p("settlement").str))

  def detail(tenant: String, requestId: String, timeline: String => List[AuditRow]): PaymentRequestDetail =
    migrate()
    refresh(tenant, requestId)
    val found = rows(s"SELECT $rowCols, r.reference, r.summary, r.modes::text, r.withheld::text, r.route::text $rowFrom WHERE r.tenant_id=? AND r.request_id=?", tenant, requestId)(x =>
      (row(x), x.getString(17), x.getString(18), x.getString(19), x.getString(20), x.getString(21))).headOption
    val (r, reference, summary, modes, withheld, route) = found.getOrElse(throw ToolError("unknown_request", s"no payment request $requestId for $tenant"))
    val pays = rows(s"SELECT $payCols FROM processor_payments WHERE tenant_id=? AND request_id=? ORDER BY at", tenant, requestId)(payRow)
    val sids = pays.flatMap(_.settlementId).distinct
    PaymentRequestDetail(r, reference, summary, ujson.read(modes).arr.toList.map(modeView),
      ujson.read(withheld).arr.toList.map(w => PayInstruction(w("label").str, w("value").str)), scala.util.Try(routeAnswer(ujson.read(route))).toOption, pays,
      sids.flatMap(s => rows(s"SELECT $setCols FROM processor_settlements WHERE tenant_id=? AND settlement_id=?", tenant, s)(setRow)),
      (timeline(requestId) ++ pays.flatMap(p => timeline(p.processor + ":" + p.paymentId)) ++ sids.flatMap(timeline)).distinctBy(_.id).sortBy(_.id))

  /** The customer's pay page, by its token. Only what they need: who to pay, how much, and how. */
  def publicPage(tenant: String, token: String): Option[PublicPayPage] =
    migrate()
    val rid = rows("SELECT request_id FROM payment_requests WHERE tenant_id=? AND token=?", tenant, token)(_.getString(1)).headOption
    rid.map { id =>
      refresh(tenant, id)
      rows("""SELECT t.name, r.invoice_id, r.request_id, r.reference, r.currency, r.amount_cents, i.open_cents, r.status, to_char(r.expires_at, 'YYYY-MM-DD'), r.modes::text
              FROM payment_requests r JOIN invoices i USING (invoice_id) JOIN tenants t ON t.tenant_id = r.tenant_id WHERE r.tenant_id=? AND r.request_id=?""", tenant, id)(x =>
        val st = x.getString(8)
        // modes waiting for compliance are not shown to the customer until cleared
        val ms = if Set("open", "partially_paid").contains(st) then ujson.read(x.getString(10)).arr.toList.map(modeView) else Nil
        PublicPayPage(x.getString(1), x.getString(2), x.getString(3), x.getString(4), x.getString(5), x.getLong(6), x.getLong(7), st, x.getString(9), ms)).head
    }
