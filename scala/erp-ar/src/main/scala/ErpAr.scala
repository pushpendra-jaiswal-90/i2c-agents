// erp-ar MCP server: accounts receivable for every tenant. Open items, payer resolution, cash posting
// (deductions, TDS credit and bank charges each to their own ledger), invoice data and invoice templates.

import i2c.common.*
import i2c.common.Tools.*
import io.modelcontextprotocol.modern.server.feature.McpSyncTool
import java.util.{List as JList, Map as JMap}
import scala.jdk.CollectionConverters.*
import scala.util.Using

object ArTools:
  private def jmap(kv: (String, Any)*): JMap[String, Object] =
    val m = new java.util.LinkedHashMap[String, Object]()
    kv.foreach((k, v) => m.put(k, v match
      case l: Long => Long.box(l); case i: Int => Int.box(i); case b: Boolean => Boolean.box(b)
      case Some(x) => x.asInstanceOf[Object]; case None => null
      case l: List[?] => JList.copyOf(l.asJava.asInstanceOf[java.util.Collection[Object]])
      case o => o.asInstanceOf[Object]))
    m

  private def tdsRates(arr: java.sql.Array): List[Int] =
    Option(arr).map(_.getArray.asInstanceOf[Array[Integer]].toList.map(_.intValue)).getOrElse(Nil)

  // ---- get_open_items ----
  val getOpenItems: McpSyncTool = tool("get_open_items",
    "Open invoices (open_cents > 0) for one customer of one tenant, with currency and taxable value (for TDS), plus the TDS rates the customer may withhold. Read-only.",
    schema("tenant_id" -> str, "customer_id" -> str)("tenant_id", "customer_id")) { a =>
    Using.resource(Db.conn()) { c =>
      val cr = Db.ps(c, "SELECT tds_rates_bps FROM customers WHERE tenant_id=? AND customer_id=?", a.tenant, a.str("customer_id")).executeQuery()
      if !cr.next() then throw ToolError("customer_not_found", s"${a.str("customer_id")} is not a customer of ${a.tenant}")
      val rates = tdsRates(cr.getArray(1))
      val items = Db.rows(Db.ps(c,
        "SELECT invoice_id, customer_id, currency, amount_cents, taxable_cents, open_cents, due_date FROM invoices " +
        "WHERE tenant_id=? AND customer_id=? AND open_cents > 0 ORDER BY due_date, invoice_id", a.tenant, a.str("customer_id")).executeQuery()) { r =>
        jmap("invoice_id" -> r.getString(1), "customer_id" -> r.getString(2), "currency" -> r.getString(3),
          "amount_cents" -> r.getLong(4), "taxable_cents" -> r.getLong(5), "open_cents" -> r.getLong(6), "due_date" -> r.getDate(7).toString)
      }
      jmap("tenant_id" -> a.tenant, "customer_id" -> a.str("customer_id"), "tds_rates_bps" -> rates, "items" -> items)
    }
  }

  // ---- resolve_payer ----
  val resolvePayer: McpSyncTool = tool("resolve_payer",
    "Find which customer sent a payment when the bank file does not say: by the virtual account it was paid into, the payer's UPI VPA, " +
      "the payer's bank account, the payer name, or (last) open invoice numbers quoted in the narrative, when they all belong to one customer. " +
      "Returns found=false when nothing matches. Read-only.",
    schema("tenant_id" -> str, "virtual_account" -> strOrNull, "vpa" -> strOrNull, "account" -> strOrNull, "name" -> strOrNull, "narrative" -> strOrNull)("tenant_id")) { a =>
    Using.resource(Db.conn()) { c =>
      val tries = List(
        "virtual_account" -> a.strOpt("virtual_account").map(_.toUpperCase),
        "vpa" -> a.strOpt("vpa").map(_.toLowerCase),
        "account" -> a.strOpt("account").map(_.toUpperCase),
        "name" -> a.strOpt("name").map(_.toUpperCase.trim))
      tries.collectFirst(Function.unlift { (kind, v) =>
        v.flatMap { value =>
          val rs = Db.ps(c, "SELECT p.customer_id, c.tds_rates_bps FROM payer_ids p JOIN customers c USING (customer_id) WHERE p.tenant_id=? AND p.kind=? AND p.value=?",
            a.tenant, kind, value).executeQuery()
          if rs.next() then Some(jmap("found" -> true, "customer_id" -> rs.getString(1), "matched_on" -> kind, "tds_rates_bps" -> tdsRates(rs.getArray(2)))) else None
        }
      }).orElse(a.strOpt("narrative").filter(_.trim.nonEmpty).flatMap { n =>
        // Invoice numbers in the remarks ("NEFT CR-...-INV-IN-1005"): only if every one quoted belongs to the same customer.
        val rs = Db.ps(c, """SELECT DISTINCT i.customer_id, c.tds_rates_bps FROM invoices i JOIN customers c USING (customer_id)
                             WHERE i.tenant_id=? AND i.open_cents > 0 AND position(upper(i.invoice_id) in upper(?)) > 0""", a.tenant, n).executeQuery()
        val hits = Iterator.continually(rs).takeWhile(_.next()).map(r => (r.getString(1), tdsRates(r.getArray(2)))).toList
        hits match
          case List((cid, rates)) => Some(jmap("found" -> true, "customer_id" -> cid, "matched_on" -> "invoice_reference", "tds_rates_bps" -> rates))
          case _ => None
      }).getOrElse(jmap("found" -> false, "customer_id" -> None, "matched_on" -> None, "tds_rates_bps" -> List()))
    }
  }

  // ---- post_application ----
  private val adjSchema = JMap.of("type", "object", "properties", JMap.of("amount_cents", int, "reason_code", str))
  private val appSchema = JMap.of("type", "object",
    "properties", JMap.of("invoice_id", str, "applied_cents", int, "deduction_cents", int, "reason_code", strOrNull,
      "match_method", str, "adjustments", arr(adjSchema), "bank_charges_cents", int),
    "required", JList.of("invoice_id", "applied_cents", "deduction_cents"))

  val postApplication: McpSyncTool = tool("post_application",
    "Post a cash application to the tenant's ledger: reduce open balances; open customer deductions for the Deductions agent; " +
      "record TDS the customer withheld as a tax credit to match with Form 26AS; book bank charges to expense. " +
      "Applied amounts must sum to total_cents. Idempotent on idempotency_key. dry_run=true validates without writing. " +
      "Above the approval threshold for the currency the gateway requires approval_token.",
    schema("tenant_id" -> str, "payment_ref" -> str, "idempotency_key" -> str, "currency" -> str, "total_cents" -> int,
      "applications" -> arr(appSchema), "dry_run" -> bool, "approval_token" -> str)(
      "tenant_id", "payment_ref", "idempotency_key", "currency", "total_cents", "applications", "dry_run")) { a =>
    val tenant = a.tenant
    val paymentRef = a.str("payment_ref")
    val key = a.str("idempotency_key")
    val total = a.long("total_cents")
    val ccy = a.str("currency")
    val dryRun = a.bool("dry_run")
    val apps = a.list("applications")
    if apps.isEmpty then throw ToolError("no_applications", "applications must not be empty")
    val applied = apps.map(_.long("applied_cents")).sum
    if applied != total then throw ToolError("amount_mismatch", s"applications sum to $applied but total_cents is $total")
    for x <- apps do
      val adj = if x.has("adjustments") then x.list("adjustments").map(_.long("amount_cents")).sum else 0L
      if adj != 0 && adj != x.long("deduction_cents") then
        throw ToolError("amount_mismatch", s"${x.str("invoice_id")}: adjustments sum to $adj but deduction_cents is ${x.long("deduction_cents")}")

    Using.resource(Db.conn()) { c =>
      c.setAutoCommit(false)
      try
        if !dryRun then
          val guard = Db.ps(c, """SELECT coalesce(policy#>>'{autonomy,cash_application}','shadow') <> 'shadow'
            AND NOT coalesce((policy#>>'{kill_switches,cash_application}')::boolean,false)
            AND NOT (coalesce((policy#>>'{period_freeze,active}')::boolean,false)
              AND coalesce((policy#>>'{period_freeze,until}')::date >= current_date,true))
            FROM tenant_policy WHERE tenant_id=? FOR SHARE""",tenant).executeQuery()
          if !guard.next() || !guard.getBoolean(1) then throw ToolError("posting_blocked","Shadow, freeze or kill switch prevents ledger writes")
        val pr = Db.ps(c, "SELECT posting_id FROM postings WHERE idempotency_key = ?", key).executeQuery()
        if pr.next() then
          c.rollback()
          jmap("status" -> "already_posted", "posting_id" -> pr.getString(1), "dry_run" -> dryRun)
        else
          for x <- apps do
            val inv = x.str("invoice_id")
            val charges = if x.has("bank_charges_cents") then x.long("bank_charges_cents") else 0L
            val need = x.long("applied_cents") + x.long("deduction_cents") + charges
            val r = Db.ps(c, "SELECT open_cents, currency, tenant_id FROM invoices WHERE invoice_id = ? FOR UPDATE", inv).executeQuery()
            if !r.next() || r.getString(3) != tenant then throw ToolError("invoice_not_found", s"$inv is not an invoice of $tenant")
            if r.getString(2) != ccy then throw ToolError("currency_mismatch", s"$inv is in ${r.getString(2)}, the payment is in $ccy")
            if need > r.getLong(1) then throw ToolError("exceeds_open_balance", s"$inv has ${r.getLong(1)} open, posting needs $need")
          val postingId = s"P-$tenant-$paymentRef"
          if dryRun then
            c.rollback()
            jmap("status" -> "valid", "posting_id" -> postingId, "dry_run" -> true)
          else
            Db.ps(c, "INSERT INTO postings(posting_id, tenant_id, payment_ref, idempotency_key, currency, total_cents) VALUES (?,?,?,?,?,?)",
              postingId, tenant, paymentRef, key, ccy, total).executeUpdate()
            var deductions = 0; var tds = 0L; var charges = 0L
            for x <- apps do
              val inv = x.str("invoice_id")
              val ded = x.long("deduction_cents")
              val chg = if x.has("bank_charges_cents") then x.long("bank_charges_cents") else 0L
              Db.ps(c, "INSERT INTO applications(posting_id, invoice_id, applied_cents, deduction_cents, reason_code) VALUES (?,?,?,?,?)",
                postingId, inv, x.long("applied_cents"), ded, x.strOpt("reason_code")).executeUpdate()
              Db.ps(c, "UPDATE invoices SET open_cents = open_cents - ?, paid_at = CASE WHEN open_cents - ? = 0 THEN coalesce(paid_at, current_date) ELSE paid_at END WHERE invoice_id = ?",
                x.long("applied_cents") + ded + chg, x.long("applied_cents") + ded + chg, inv).executeUpdate()
              // Split the deduction by reason: TDS is a tax credit, everything else a customer deduction.
              val adjs = if x.has("adjustments") && x.list("adjustments").nonEmpty then x.list("adjustments").map(j => (j.str("reason_code"), j.long("amount_cents")))
                         else if ded > 0 then List((x.strOpt("reason_code").getOrElse("UNSPECIFIED"), ded)) else Nil
              for (reason, amt) <- adjs if amt > 0 do
                if reason.toUpperCase.startsWith("TDS") then
                  tds += amt
                  Db.ps(c, "INSERT INTO tds_receivable(tenant_id, payment_ref, invoice_id, customer_id, amount_cents, rate_code) " +
                    "SELECT ?, ?, invoice_id, customer_id, ?, ? FROM invoices WHERE invoice_id = ?", tenant, paymentRef, amt, reason, inv).executeUpdate()
                else
                  deductions += 1
                  Db.ps(c, "INSERT INTO deductions(tenant_id, payment_ref, invoice_id, amount_cents, reason_code) VALUES (?,?,?,?,?)",
                    tenant, paymentRef, inv, amt, reason).executeUpdate()
              if chg > 0 then
                charges += chg
                Db.ps(c, "INSERT INTO bank_charges(tenant_id, payment_ref, invoice_id, currency, amount_cents) VALUES (?,?,?,?,?)",
                  tenant, paymentRef, inv, ccy, chg).executeUpdate()
            if deductions > 0 then
              // Hand-off to the Deductions agent: the "short-pay decomposed" event.
              Db.ps(c, "INSERT INTO events(tenant_id, type, payload) VALUES (?, 'short_pay_decomposed', ?::jsonb)", tenant,
                json.writeValueAsString(JMap.of("payment_ref", paymentRef, "posting_id", postingId, "deductions", Int.box(deductions)))).executeUpdate()
            c.commit()
            jmap("status" -> "posted", "posting_id" -> postingId, "dry_run" -> false, "deductions_opened" -> deductions,
              "tds_credit_cents" -> tds, "bank_charges_cents" -> charges)
      catch case e: Exception => { c.rollback(); throw e }
    }
  }

  // ---- invoices for rendering ----
  val listInvoices: McpSyncTool = tool("list_invoices",
    "Invoice ids of one tenant, newest first, optionally only those with an open balance. Read-only.",
    schema("tenant_id" -> str, "open_only" -> bool)("tenant_id")) { a =>
    Using.resource(Db.conn()) { c =>
      val ids = Db.rows(Db.ps(c, s"SELECT invoice_id FROM invoices WHERE tenant_id=? ${if a.bool("open_only") then "AND open_cents > 0" else ""} " +
        "AND EXISTS (SELECT 1 FROM invoice_lines l WHERE l.invoice_id = invoices.invoice_id) ORDER BY invoice_date DESC, invoice_id", a.tenant).executeQuery())(_.getString(1))
      jmap("tenant_id" -> a.tenant, "invoice_ids" -> ids)
    }
  }

  val getInvoiceDocument: McpSyncTool = tool("get_invoice_document",
    "Everything needed to render one invoice: the tenant's letterhead (name, bank, terms, colours) and the invoice input for " +
      "documents/compute_invoice and documents/render_document (seller, buyer, lines, currency, UPI VPA). Read-only.",
    schema("tenant_id" -> str, "invoice_id" -> str)("tenant_id", "invoice_id")) { a =>
    Using.resource(Db.conn()) { c =>
      val t = Db.ps(c, "SELECT name, country, gstin, address_line1, city, pin, state_code, upi_vpa, brand_color, invoice_terms FROM tenants WHERE tenant_id=?", a.tenant).executeQuery()
      if !t.next() then throw ToolError("tenant_not_found", a.tenant)
      val i = Db.ps(c, "SELECT i.invoice_id, i.currency, i.invoice_date, i.due_date, c.name, c.gstin, c.address_line1, c.city, c.pin, c.state_code, c.country " +
        "FROM invoices i JOIN customers c USING (customer_id) WHERE i.tenant_id=? AND i.invoice_id=?", a.tenant, a.str("invoice_id")).executeQuery()
      if !i.next() then throw ToolError("invoice_not_found", s"${a.str("invoice_id")} is not an invoice of ${a.tenant}")
      val bank = Db.ps(c, "SELECT bank_name, account_no, bank_id FROM tenant_bank_accounts WHERE tenant_id=? AND currency=? ORDER BY is_default_for_payments DESC LIMIT 1",
        a.tenant, i.getString(2)).executeQuery()
      val bankMap = if bank.next() then jmap("name" -> bank.getString(1), "account" -> bank.getString(2), "ifsc" -> bank.getString(3)) else null
      val lines = Db.rows(Db.ps(c, "SELECT description, hsn, quantity, unit, unit_price_cents, discount_cents, tax_rate_bps FROM invoice_lines WHERE invoice_id=? ORDER BY line_no",
        a.str("invoice_id")).executeQuery()) { r =>
        jmap("description" -> r.getString(1), "hsn" -> r.getString(2), "quantity" -> r.getString(3), "unit" -> r.getString(4),
          "unit_price_cents" -> r.getLong(5), "discount_cents" -> r.getLong(6), "tax_rate_bps" -> r.getLong(7))
      }
      if lines.isEmpty then throw ToolError("no_lines", s"${a.str("invoice_id")} has no lines to render")
      val tenantCountry = t.getString(2)
      val tenantMap = jmap("name" -> t.getString(1), "brand_color" -> t.getString(9), "terms" -> t.getString(10), "logo_url" -> "")
      if bankMap != null then tenantMap.put("bank", bankMap)
      val invoice = jmap(
        "invoice_no" -> i.getString(1), "currency" -> i.getString(2), "invoice_date" -> i.getDate(3).toString, "due_date" -> i.getDate(4).toString,
        "round_off" -> (i.getString(2) == "INR"), "doc_type" -> "INV",
        "upi_vpa" -> (if i.getString(2) == "INR" then Option(t.getString(8)) else None),
        "seller" -> jmap("legal_name" -> t.getString(1), "gstin" -> Option(t.getString(3)), "line1" -> t.getString(4), "city" -> t.getString(5),
          "pin" -> t.getString(6), "state_code" -> Option(t.getString(7)), "country" -> tenantCountry),
        "buyer" -> jmap("legal_name" -> i.getString(5), "gstin" -> Option(i.getString(6)), "line1" -> i.getString(7), "city" -> i.getString(8),
          "pin" -> i.getString(9), "state_code" -> Option(i.getString(10)), "country" -> i.getString(11)),
        "lines" -> lines)
      jmap("tenant" -> tenantMap, "invoice" -> invoice)
    }
  }

  // ---- customer features for churn and credit risk ----
  private val featuresSql = """
    WITH t AS (SELECT base_currency AS ccy FROM tenants WHERE tenant_id = ?),
    cust AS (SELECT customer_id, credit_limit_cents FROM customers WHERE tenant_id = ? AND (?::text IS NULL OR customer_id = ?)),
    inv AS (SELECT i.* FROM invoices i JOIN cust USING (customer_id), t WHERE i.tenant_id = ? AND i.currency = t.ccy),
    monthly AS (  -- 12 rolling 30-day windows ending on as_of, oldest first (no partial calendar month at the end)
      SELECT c.customer_id, array_agg(coalesce(x.v, 0) ORDER BY k.k DESC) AS series
      FROM cust c CROSS JOIN generate_series(0, 11) AS k(k)
      LEFT JOIN (SELECT customer_id, (?::date - invoice_date) / 30 AS k, sum(amount_cents) AS v FROM inv
                 WHERE invoice_date <= ?::date AND invoice_date > ?::date - 360 GROUP BY 1, 2) x ON x.customer_id = c.customer_id AND x.k = k.k
      GROUP BY c.customer_id),
    dates AS (SELECT DISTINCT customer_id, invoice_date FROM inv WHERE invoice_date > ?::date - 365 AND invoice_date <= ?::date),
    gaps AS (SELECT customer_id, invoice_date - lag(invoice_date) OVER (PARTITION BY customer_id ORDER BY invoice_date) AS g FROM dates),
    gap AS (SELECT customer_id, percentile_cont(0.5) WITHIN GROUP (ORDER BY g) AS median_gap FROM gaps WHERE g IS NOT NULL GROUP BY 1),
    agg AS (
      SELECT customer_id,
        count(*) FILTER (WHERE invoice_date > ?::date - 365 AND invoice_date <= ?::date) AS invoices_12m,
        max(invoice_date) FILTER (WHERE invoice_date <= ?::date) AS last_order,
        avg(paid_at - invoice_date) FILTER (WHERE paid_at > ?::date - 90 AND paid_at <= ?::date) AS dtp_recent,
        avg(paid_at - invoice_date) FILTER (WHERE paid_at > ?::date - 365 AND paid_at <= ?::date - 90) AS dtp_prior,
        avg(greatest(paid_at - due_date, 0)) FILTER (WHERE paid_at > ?::date - 90 AND paid_at <= ?::date) AS late_recent,
        coalesce(sum(open_cents), 0) AS open_c,
        coalesce(sum(open_cents) FILTER (WHERE due_date < ?::date), 0) AS overdue,
        coalesce(sum(open_cents) FILTER (WHERE due_date < ?::date - 60), 0) AS overdue60,
        coalesce(sum(open_cents) FILTER (WHERE due_date < ?::date - 90), 0) AS overdue90
      FROM inv GROUP BY customer_id),
    ded AS (SELECT customer_id, count(*) AS n, sum(d.amount_cents) AS v FROM deductions d JOIN invoices i USING (invoice_id)
            WHERE d.tenant_id = ? AND d.created_at > ?::date - 365 GROUP BY 1),
    pend AS (SELECT customer_id, sum(amount_cents) AS v FROM orders
             WHERE tenant_id = ? AND status IN ('pending_credit', 'approved', 'approved_with_conditions') GROUP BY 1)
    SELECT c.customer_id, t.ccy, m.series, coalesce(a.invoices_12m, 0), ?::date - a.last_order, gap.median_gap,
           a.dtp_recent, a.dtp_prior, a.late_recent, coalesce(a.open_c, 0), coalesce(a.overdue, 0), coalesce(a.overdue60, 0),
           coalesce(a.overdue90, 0), coalesce(ded.n, 0), coalesce(ded.v, 0), c.credit_limit_cents, coalesce(pend.v, 0)
    FROM cust c CROSS JOIN t JOIN monthly m USING (customer_id) LEFT JOIN agg a USING (customer_id)
    LEFT JOIN gap USING (customer_id) LEFT JOIN ded USING (customer_id) LEFT JOIN pend USING (customer_id)
    ORDER BY c.customer_id"""

  def features(c: java.sql.Connection, tenant: String, asOf: java.sql.Date, customer: Option[String]): List[JMap[String, Object]] =
    val cu = customer.orNull
    val params: Seq[Any] = Seq(tenant, tenant, cu, cu, tenant, asOf, asOf, asOf, asOf, asOf, asOf, asOf, asOf, asOf, asOf, asOf, asOf, asOf, asOf,
      asOf, asOf, asOf, tenant, asOf, tenant, asOf)
    val ps = c.prepareStatement(featuresSql)
    params.zipWithIndex.foreach { (v, i) => v match
      case null => ps.setNull(i + 1, java.sql.Types.VARCHAR)
      case d: java.sql.Date => ps.setDate(i + 1, d)
      case s: String => ps.setString(i + 1, s)
      case o => ps.setObject(i + 1, o)
    }
    def optD(r: java.sql.ResultSet, i: Int): Option[Double] = Option(r.getBigDecimal(i)).map(_.doubleValue)
    Db.rows(ps.executeQuery()) { r =>
      val series = r.getArray(3).getArray.asInstanceOf[Array[AnyRef]].toList.map(x => Long.box(x.asInstanceOf[Number].longValue))
      jmap("customer_id" -> r.getString(1), "currency" -> r.getString(2), "monthly_orders_cents" -> series, "orders_12m" -> r.getLong(4),
        "days_since_last_order" -> Option(r.getObject(5)).map(x => Long.box(x.asInstanceOf[Number].longValue)),
        "median_order_gap_days" -> Option(r.getObject(6)).map(x => Double.box(x.asInstanceOf[Number].doubleValue)),
        "avg_days_to_pay_recent" -> optD(r, 7).map(Double.box), "avg_days_to_pay_prior" -> optD(r, 8).map(Double.box),
        "avg_days_late_recent" -> optD(r, 9).map(Double.box), "invoices_12m" -> r.getLong(4),
        "open_cents" -> r.getLong(10), "overdue_cents" -> r.getLong(11), "overdue_60_cents" -> r.getLong(12), "overdue_90_cents" -> r.getLong(13),
        "deductions_12m" -> r.getLong(14), "deductions_12m_cents" -> r.getLong(15),
        "credit_limit_cents" -> Option(r.getObject(16)).map(x => Long.box(x.asInstanceOf[Number].longValue)), "pending_orders_cents" -> r.getLong(17))
    }

  val getCustomerFeatures: McpSyncTool = tool("get_customer_features",
    "Ledger features for churn and credit-risk scoring, per customer of a tenant, as of a date: 12 months of order value, order gaps, " +
      "days to pay (recent and prior), lateness, open/overdue/60+/90+ balances, deductions, credit limit and pending orders. " +
      "In the tenant's base currency. Optional customer_id for one customer. Read-only.",
    schema("tenant_id" -> str, "as_of" -> str, "customer_id" -> strOrNull)("tenant_id", "as_of")) { a =>
    val asOf = java.sql.Date.valueOf(a.str("as_of"))
    Using.resource(Db.conn())(c => jmap("tenant_id" -> a.tenant, "as_of" -> a.str("as_of"), "customers" -> features(c, a.tenant, asOf, a.strOpt("customer_id"))))
  }

  val listPendingOrders: McpSyncTool = tool("list_pending_orders",
    "Orders waiting for a credit decision (status pending_credit), oldest first. Read-only.",
    schema("tenant_id" -> str)("tenant_id")) { a =>
    Using.resource(Db.conn()) { c =>
      jmap("orders" -> Db.rows(Db.ps(c, "SELECT order_id, customer_id, order_date, currency, amount_cents FROM orders WHERE tenant_id=? AND status='pending_credit' ORDER BY order_date, order_id",
        a.tenant).executeQuery())(r => jmap("order_id" -> r.getString(1), "customer_id" -> r.getString(2), "order_date" -> r.getDate(3).toString,
        "currency" -> r.getString(4), "amount_cents" -> r.getLong(5))))
    }
  }

  private val orderStatuses = Set("approved", "approved_with_conditions", "held", "prepay_requested")
  val setOrderStatus: McpSyncTool = tool("set_order_status",
    "Record the credit decision on an order: approved | approved_with_conditions | held | prepay_requested, with the assessment and who decided " +
      "(an agent run id or a person). Only orders still pending, or a person releasing a hold, can change.",
    schema("tenant_id" -> str, "order_id" -> str, "status" -> str, "decided_by" -> str, "decision" -> JMap.of("type", "object"))("tenant_id", "order_id", "status", "decided_by")) { a =>
    val st = a.str("status")
    if !orderStatuses.contains(st) then throw ToolError("invalid_status", s"$st (${orderStatuses.mkString(", ")})")
    val decision = Option(a.m.get("decision")).map(d => io.modelcontextprotocol.json.McpJsonDefaults.getMapper().writeValueAsString(d)).orNull
    Using.resource(Db.conn()) { c =>
      val n = Db.ps(c, """UPDATE orders SET status=?, decision=coalesce(?::jsonb, decision), decided_by=?, decided_at=now()
                          WHERE tenant_id=? AND order_id=? AND (status='pending_credit' OR (status IN ('held','prepay_requested') AND ? NOT LIKE 'risk-%'))""",
        st, decision, a.str("decided_by"), a.tenant, a.str("order_id"), a.str("decided_by")).executeUpdate()
      if n == 0 then throw ToolError("order_not_changeable", s"${a.str("order_id")} is not pending for ${a.tenant}")
      jmap("order_id" -> a.str("order_id"), "status" -> st)
    }
  }

  val all: List[McpSyncTool] = List(getOpenItems, resolvePayer, postApplication, listInvoices, getInvoiceDocument,
    getCustomerFeatures, listPendingOrders, setOrderStatus) ++
    Templates.tools(Set("invoice", "credit_note", "debit_note"))

@main def run(): Unit = Tools.serve("erp-ar", "ERP accounts receivable", ArTools.all)
