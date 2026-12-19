package i2c.agents

import java.util.UUID

/** Unapplied cash: money received and held on account (overpayments, advances, unknown invoices). An analyst re-applies
  * it to an invoice, through the one ledger writer, or requests a refund, which a second person approves. */
object Unapplied:
  final case class Balance(paymentRef: String, customer: Option[String], currency: String, heldCents: Long, openCents: Long, since: String)

  def balances(tenant: String): List[Balance] =
    Platform.migrate()
    Db.use(db => Db.rows(db,
      """SELECT payment_ref, max(customer_id), currency, sum(amount_cents) FILTER (WHERE kind='held'), sum(amount_cents), to_char(min(at),'YYYY-MM-DD')
         FROM on_account WHERE tenant_id=? GROUP BY payment_ref, currency HAVING sum(amount_cents) > 0 ORDER BY min(at)""", tenant)(r =>
      Balance(r.getString(1), Option(r.getString(2)), r.getString(3), r.getLong(4), r.getLong(5), r.getString(6))))

  private def balance(tenant: String, ref: String): Balance =
    balances(tenant).find(_.paymentRef == ref).getOrElse(throw ToolError("not_found", s"no cash on account for $ref"))

  /** Apply held cash to an open invoice of the same customer and currency. */
  def reapply(tenant: String, ref: String, invoiceId: String, amount: Long, by: String): String =
    val b = balance(tenant, ref)
    if amount <= 0 || amount > b.openCents then throw ToolError("invalid_amount", s"between 1 and ${b.openCents}")
    val (cust, ccy, open) = Db.use(db => Db.rows(db, "SELECT customer_id, currency, open_cents FROM invoices WHERE tenant_id=? AND invoice_id=?", tenant, invoiceId)(r =>
      (r.getString(1), r.getString(2), r.getLong(3)))).headOption.getOrElse(throw ToolError("not_found", s"no invoice $invoiceId"))
    if ccy != b.currency then throw ToolError("currency_mismatch", s"$invoiceId is in $ccy, the cash is in ${b.currency}")
    if b.customer.exists(_ != cust) then throw ToolError("customer_mismatch", s"$invoiceId belongs to $cust, the cash came from ${b.customer.get}")
    if amount > open then throw ToolError("exceeds_open_balance", s"$invoiceId has $open open")
    val n = Db.use(db => Db.rows(db, "SELECT count(*) FROM on_account WHERE tenant_id=? AND payment_ref=? AND kind='reapplied'", tenant, ref)(_.getInt(1))).head + 1
    val postRef = s"$ref~R$n"
    val mcp = Mcp(CashApp.agentId, s"reapply-${UUID.randomUUID().toString.take(8)}", tenant)
    val args = ujson.Obj("tenant_id" -> tenant, "payment_ref" -> postRef, "idempotency_key" -> s"reapply:$tenant:$postRef", "currency" -> ccy,
      "total_cents" -> amount, "applications" -> ujson.Arr(ujson.Obj("invoice_id" -> invoiceId, "applied_cents" -> amount, "deduction_cents" -> 0,
        "reason_code" -> "ON_ACCOUNT", "match_method" -> "manual")), "dry_run" -> true)
    mcp.call("erp-ar", "post_application", args)
    args("dry_run") = false
    mcp.call("erp-ar", "post_application", args)
    Db.use(db => Db.exec(db, "INSERT INTO on_account(tenant_id, payment_ref, customer_id, currency, amount_cents, kind, invoice_id, by_whom) VALUES (?,?,?,?,?,'reapplied',?,?)",
      tenant, ref, cust, ccy, -amount, invoiceId, by))
    Audit.log(tenant, by, "unapplied.reapplied", ref, ujson.Obj("invoice_id" -> invoiceId, "amount_cents" -> amount, "posting_ref" -> postRef))
    Outbox.emit(tenant, "cash.reapplied", ref, ujson.Obj("payment_ref" -> ref, "invoice_id" -> invoiceId, "currency" -> ccy, "amount_cents" -> amount), Some(s"reapply:$tenant:$postRef"))
    postRef

  final case class Refund(id: String, paymentRef: String, customer: Option[String], currency: String, amount: Long, reason: String, status: String,
                          requestedBy: String, requestedAt: String, decidedBy: Option[String], ownerException: Boolean)

  def refunds(tenant: String): List[Refund] =
    Platform.migrate()
    Db.use(db => Db.rows(db,
      "SELECT id, payment_ref, customer_id, currency, amount_cents, reason, status, requested_by, to_char(requested_at,'YYYY-MM-DD HH24:MI'), decided_by, owner_exception FROM refund_requests WHERE tenant_id=? ORDER BY requested_at DESC",
      tenant)(r => Refund(r.getString(1), r.getString(2), Option(r.getString(3)), r.getString(4), r.getLong(5), r.getString(6), r.getString(7),
      r.getString(8), r.getString(9), Option(r.getString(10)), r.getBoolean(11))))

  def requestRefund(tenant: String, ref: String, amount: Long, reason: String, by: String): Refund =
    val b = balance(tenant, ref)
    val pending = refunds(tenant).filter(r => r.paymentRef == ref && r.status == "pending").map(_.amount).sum
    if amount <= 0 || amount + pending > b.openCents then throw ToolError("invalid_amount", s"at most ${b.openCents - pending} can be refunded")
    if reason.trim.length < 5 then throw ToolError("reason_required", "say why the money goes back")
    val id = s"RF-${UUID.randomUUID().toString.take(8)}"
    Db.use(db => Db.exec(db, "INSERT INTO refund_requests(id, tenant_id, payment_ref, customer_id, currency, amount_cents, reason, requested_by) VALUES (?,?,?,?,?,?,?,?)",
      id, tenant, ref, b.customer, b.currency, amount, reason.trim, by))
    Audit.log(tenant, by, "refund.requested", id, ujson.Obj("payment_ref" -> ref, "amount_cents" -> amount, "currency" -> b.currency, "reason" -> reason.trim))
    refunds(tenant).find(_.id == id).get

  /** Second-person approval; the Owner may approve its own request when the tenant allows the Owner role. */
  def decideRefund(tenant: String, id: String, by: String, approve: Boolean, ownerException: Boolean, ceiling: Option[Long]): Refund =
    val r = refunds(tenant).find(_.id == id).getOrElse(throw ToolError("not_found", s"no refund $id"))
    if r.status != "pending" then throw ToolError("already_decided", s"$id is ${r.status}")
    val self = r.requestedBy.equalsIgnoreCase(by)
    if self && !ownerException then throw ToolError("segregation_of_duties", s"${r.requestedBy} requested $id; a different person must approve it")
    if self && !Policy.get(tenant)("owner_role_enabled").bool then throw ToolError("owner_role_disabled", "the Owner role is switched off for this tenant")
    if approve then ceiling.filter(r.amount > _).foreach(c => throw ToolError("above_ceiling", s"above your refund limit of ${Explain.money(c, r.currency)}"))
    if approve && r.amount > balance(tenant, r.paymentRef).openCents then throw ToolError("insufficient", "the cash on account is no longer enough")
    Db.use { db =>
      Db.exec(db, "UPDATE refund_requests SET status=?, decided_by=?, decided_at=now(), owner_exception=? WHERE id=?", if approve then "approved" else "rejected", by, self, id)
      if approve then
        Db.exec(db, "INSERT INTO on_account(tenant_id, payment_ref, customer_id, currency, amount_cents, kind, by_whom) VALUES (?,?,?,?,?,'refunded',?)",
          tenant, r.paymentRef, r.customer.orNull, r.currency, -r.amount, by)
        Outbox.emitIn(db, tenant, "refund.approved", id, ujson.Obj("refund_id" -> id, "payment_ref" -> r.paymentRef, "customer_id" -> r.customer.map(ujson.Str(_)).getOrElse(ujson.Null),
          "currency" -> r.currency, "amount_cents" -> r.amount), Some(s"refund:$tenant:$id"))
    }
    Audit.log(tenant, by, if !approve then "refund.rejected" else if self then "refund.approved_by_owner" else "refund.approved", id,
      ujson.Obj("requested_by" -> r.requestedBy, "amount_cents" -> r.amount, "owner_exception" -> self))
    refunds(tenant).find(_.id == id).get
