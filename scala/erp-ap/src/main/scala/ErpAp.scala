// erp-ap MCP server: accounts payable for every tenant. Bills due, payment-run proposals with TDS and
// rail choice, release behind an approval, bank status (pain.002) and statement debits, payment advices.

import i2c.common.*
import i2c.common.Tools.*
import io.modelcontextprotocol.modern.server.feature.McpSyncTool
import java.sql.Connection
import java.time.{Instant, LocalDate}
import java.util.{List as JList, Map as JMap}
import scala.jdk.CollectionConverters.*
import scala.util.Using

object ApLogic:
  /** TDS on a taxable value, rounded to the nearest rupee (s.288B). Same rule as the Rust matcher. */
  def tds(taxable: Long, rateBps: Int): Long =
    val paise = (BigInt(taxable) * rateBps + 5000) / 10000
    (((paise + 50) / 100) * 100).toLong

  /** RTGS for ₹2 lakh and above (RBI minimum), NEFT below; SWIFT for other currencies; the vendor's preference wins. */
  def rail(currency: String, amount: Long, preferred: Option[String], hasVpa: Boolean, hasAccount: Boolean): String =
    preferred.filter(_.nonEmpty).getOrElse {
      if currency != "INR" then "SWIFT"
      else if !hasAccount && hasVpa then "UPI"
      else if amount >= 20_000_000L then "RTGS" else "NEFT"
    }

object ApTools:
  private def jmap(kv: (String, Any)*): JMap[String, Object] =
    val m = new java.util.LinkedHashMap[String, Object]()
    kv.foreach((k, v) => m.put(k, v match
      case l: Long => Long.box(l); case i: Int => Int.box(i); case b: Boolean => Boolean.box(b)
      case Some(x) => x.asInstanceOf[Object]; case None => null
      case l: List[?] => JList.copyOf(l.asJava.asInstanceOf[java.util.Collection[Object]])
      case o => o.asInstanceOf[Object]))
    m

  final case class Bill(billId: String, vendorId: String, vendorName: String, billNo: String, billDate: String, due: String, currency: String,
                        gross: Long, taxable: Long, open: Long, country: String, account: Option[String], bankId: Option[String], vpa: Option[String],
                        preferred: Option[String], section: Option[String], rate: Int, verified: Boolean, status: String)

  private def dueBills(c: Connection, tenant: String, asOf: LocalDate): List[Bill] =
    Db.rows(Db.ps(c,
      "SELECT b.bill_id, v.vendor_id, v.name, b.vendor_bill_no, b.bill_date, b.due_date, b.currency, b.gross_cents, b.taxable_cents, b.open_cents, " +
      "v.country, v.account_no, v.bank_id, v.vpa, v.preferred_rail, v.tds_section, v.tds_rate_bps, v.bank_verified, b.status " +
      "FROM bills b JOIN vendors v USING (vendor_id) WHERE b.tenant_id=? AND b.open_cents > 0 AND b.due_date <= ? " +
      "AND NOT EXISTS (SELECT 1 FROM payment_lines pl JOIN payments p USING (payment_id) WHERE pl.bill_id = b.bill_id AND p.status IN ('proposed','released','accepted')) " +
      "ORDER BY v.vendor_id, b.due_date, b.bill_id", tenant, asOf).executeQuery()) { r =>
      Bill(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getDate(5).toString, r.getDate(6).toString, r.getString(7),
        r.getLong(8), r.getLong(9), r.getLong(10), r.getString(11), Option(r.getString(12)), Option(r.getString(13)), Option(r.getString(14)),
        Option(r.getString(15)), Option(r.getString(16)), r.getInt(17), r.getBoolean(18), r.getString(19))
    }

  private def billMap(b: Bill) = jmap("bill_id" -> b.billId, "vendor_id" -> b.vendorId, "vendor_name" -> b.vendorName, "vendor_bill_no" -> b.billNo,
    "due_date" -> b.due, "currency" -> b.currency, "gross_cents" -> b.gross, "open_cents" -> b.open, "tds_section" -> b.section,
    "bank_verified" -> b.verified, "status" -> b.status)

  val getPayablesDue: McpSyncTool = tool("get_payables_due",
    "Approved vendor bills of one tenant with an open balance due on or before as_of (YYYY-MM-DD), not already in a payment run. Read-only.",
    schema("tenant_id" -> str, "as_of" -> str)("tenant_id", "as_of")) { a =>
    Using.resource(Db.conn())(c => jmap("tenant_id" -> a.tenant, "bills" -> dueBills(c, a.tenant, LocalDate.parse(a.str("as_of"))).map(billMap)))
  }

  val proposePaymentRun: McpSyncTool = tool("propose_payment_run",
    "Propose payment runs (one per currency) for bills due by as_of: group by vendor, deduct TDS at the vendor's section rate on the taxable value, " +
      "choose the rail (RTGS from ₹2 lakh, NEFT below, UPI for VPA-only vendors, SWIFT abroad). Vendors whose bank details are unverified, or missing, " +
      "and bills on hold are left out with a reason. blocked_vendors (from the agent's route and sanctions check) are left out with their reason. " +
      "Writes draft runs only: no money moves until a named approver releases the run.",
    schema("tenant_id" -> str, "as_of" -> str, "execution_date" -> str,
      "blocked_vendors" -> arr(JMap.of("type", "object", "properties", JMap.of("vendor_id", str, "reason", str))))("tenant_id", "as_of", "execution_date")) { a =>
    val tenant = a.tenant
    val blocked: Map[String, String] = if a.has("blocked_vendors") then a.list("blocked_vendors").map(x => x.str("vendor_id") -> x.str("reason")).toMap else Map.empty
    Db.tx { c =>
      val acct = Db.ps(c, "SELECT account_id FROM tenant_bank_accounts WHERE tenant_id=? AND is_default_for_payments", tenant).executeQuery()
      if !acct.next() then throw ToolError("no_payment_account", s"$tenant has no default bank account for payments")
      val accountId = acct.getString(1)
      val bills = dueBills(c, tenant, LocalDate.parse(a.str("as_of")))
      val excluded = List.newBuilder[JMap[String, Object]]
      val payable = bills.filter { b =>
        val why =
          if blocked.contains(b.vendorId) then Some(blocked(b.vendorId))
          else if b.status != "approved" then Some(s"bill is ${b.status}")
          else if !b.verified then Some("vendor bank details changed and not yet verified by call-back")
          else if b.account.isEmpty && b.vpa.isEmpty then Some("vendor has no bank account or VPA")
          else None
        why.foreach(w => excluded += jmap("bill_id" -> b.billId, "vendor_id" -> b.vendorId, "reason" -> w))
        why.isEmpty
      }
      val day = a.str("execution_date").replace("-", "")
      val seq = { val r = Db.ps(c, "SELECT count(*) FROM payment_runs WHERE tenant_id=?", tenant).executeQuery(); r.next(); r.getInt(1) }
      val runs = payable.groupBy(_.currency).toList.sortBy(_._1).zipWithIndex.map { case ((ccy, bs), k) =>
        val runId = s"RUN-${tenant.toUpperCase.filter(_.isLetterOrDigit).take(8)}-$day-${seq + k + 1}"
        val byVendor = bs.groupBy(_.vendorId).toList.sortBy(_._1)
        val payments = byVendor.zipWithIndex.map { case ((vid, vb), n) =>
          val lines = vb.map { b =>
            val firstPayment = b.open == b.gross
            val t = if b.country == "IN" && b.rate > 0 && firstPayment then ApLogic.tds(b.taxable, b.rate) else 0L
            (b, t, b.open - t)
          }
          val amount = lines.map(_._3).sum
          val v = vb.head
          val rail = ApLogic.rail(ccy, amount, v.preferred, v.vpa.isDefined, v.account.isDefined)
          (s"PAY-${runId.stripPrefix("RUN-")}-${n + 1}", v, rail, amount, lines)
        }
        val total = payments.map(_._4).sum
        Db.ps(c, "INSERT INTO payment_runs(run_id, tenant_id, account_id, status, total_cents, currency_mix) VALUES (?,?,?,'draft',?,?)",
          runId, tenant, accountId, total, ccy).executeUpdate()
        for (pid, v, rail, amount, lines) <- payments do
          Db.ps(c, "INSERT INTO payments(payment_id, run_id, tenant_id, vendor_id, currency, amount_cents, rail) VALUES (?,?,?,?,?,?,?)",
            pid, runId, tenant, v.vendorId, ccy, amount, rail).executeUpdate()
          for (b, t, paid) <- lines do
            Db.ps(c, "INSERT INTO payment_lines(payment_id, bill_id, gross_cents, tds_cents, tds_section, paid_cents) VALUES (?,?,?,?,?,?)",
              pid, b.billId, b.open, t, if t > 0 then b.section else None, paid).executeUpdate()
        jmap("run_id" -> runId, "currency" -> ccy, "total_cents" -> total, "status" -> "draft",
          "payments" -> payments.map { (pid, v, rail, amount, lines) =>
            jmap("payment_id" -> pid, "vendor_id" -> v.vendorId, "vendor_name" -> v.vendorName, "rail" -> rail, "amount_cents" -> amount,
              "tds_cents" -> lines.map(_._2).sum, "bills" -> lines.map(_._1.billNo))
          })
      }
      jmap("tenant_id" -> tenant, "account_id" -> accountId, "runs" -> runs, "excluded" -> excluded.result())
    }
  }

  val releasePaymentRun: McpSyncTool = tool("release_payment_run",
    "Release an approved draft payment run for the bank: the gateway requires an approval token from a named approver for the run's exact total. " +
      "Returns the payment batch (debtor account, creditors, rails, invoice references) and the bank channel and file format to build. Idempotent.",
    schema("tenant_id" -> str, "run_id" -> str, "currency" -> str, "total_cents" -> int, "execution_date" -> str, "approval_token" -> str)(
      "tenant_id", "run_id", "currency", "total_cents", "execution_date")) { a =>
    Db.tx { c =>
      val r = Db.ps(c, "SELECT r.status, r.total_cents, r.currency_mix, a.bank_name, a.account_no, a.bank_id, a.channel, a.payment_format, a.upload_layout::text, t.name, t.country, a.account_id " +
        "FROM payment_runs r JOIN tenant_bank_accounts a USING (tenant_id, account_id) JOIN tenants t USING (tenant_id) WHERE r.tenant_id=? AND r.run_id=? FOR UPDATE OF r",
        a.tenant, a.str("run_id")).executeQuery()
      if !r.next() then throw ToolError("run_not_found", a.str("run_id"))
      if r.getLong(2) != a.long("total_cents") || r.getString(3) != a.str("currency") then
        throw ToolError("amount_mismatch", s"run total is ${r.getString(3)} ${r.getLong(2)}, not ${a.str("currency")} ${a.long("total_cents")}")
      val status = r.getString(1)
      if status == "draft" then
        Db.ps(c, "UPDATE payment_runs SET status='released', released_at=now() WHERE run_id=?", a.str("run_id")).executeUpdate()
        Db.ps(c, "UPDATE payments SET status='released' WHERE run_id=?", a.str("run_id")).executeUpdate()
      else if status != "released" && status != "file_built" then throw ToolError("run_not_releasable", s"run is $status")
      val payments = Db.rows(Db.ps(c, "SELECT p.payment_id, p.amount_cents, p.currency, p.rail, v.name, v.account_no, v.bank_id, v.country, v.vpa, " +
        "(SELECT string_agg(b.vendor_bill_no, ',' ORDER BY b.vendor_bill_no) FROM payment_lines l JOIN bills b USING (bill_id) WHERE l.payment_id = p.payment_id) " +
        "FROM payments p JOIN vendors v USING (vendor_id) WHERE p.run_id=? ORDER BY p.payment_id", a.str("run_id")).executeQuery()) { p =>
        jmap("end_to_end_id" -> p.getString(1), "amount_cents" -> p.getLong(2), "currency" -> p.getString(3), "rail" -> p.getString(4),
          "creditor" -> jmap("name" -> p.getString(5), "account" -> Option(p.getString(6)).getOrElse(""), "bank_id" -> Option(p.getString(7)).getOrElse(""),
            "country" -> p.getString(8), "vpa" -> Option(p.getString(9))),
          "invoice_refs" -> Option(p.getString(10)).map(_.split(",").toList).getOrElse(Nil),
          "charge_bearer" -> (if p.getString(4) == "SWIFT" then "SHAR" else "SLEV"))
      }
      val batch = jmap("message_id" -> a.str("run_id"), "created_at" -> Instant.now().toString.take(19), "execution_date" -> a.str("execution_date"),
        "debtor" -> jmap("name" -> r.getString(10), "account" -> r.getString(5), "bank_id" -> r.getString(6), "country" -> r.getString(11)),
        "payments" -> payments)
      val layout = Option(r.getString(9)).map(s => json.readValue(s, classOf[java.util.Map[String, Object]]))
      jmap("run_id" -> a.str("run_id"), "status" -> "released", "channel" -> s"${r.getString(12)}-${r.getString(7)}", "format" -> r.getString(8),
        "layout" -> layout, "batch" -> batch)
    }
  }

  val recordPaymentFile: McpSyncTool = tool("record_payment_file",
    "Record that the bank file for a released run was built and handed to the bank channel.",
    schema("tenant_id" -> str, "run_id" -> str, "file_name" -> str)("tenant_id", "run_id", "file_name")) { a =>
    Db.tx { c =>
      val n = Db.ps(c, "UPDATE payment_runs SET status='file_built', file_name=? WHERE tenant_id=? AND run_id=? AND status IN ('released','file_built')",
        a.str("file_name"), a.tenant, a.str("run_id")).executeUpdate()
      if n == 0 then throw ToolError("run_not_released", s"${a.str("run_id")} is not released")
      jmap("run_id" -> a.str("run_id"), "status" -> "file_built", "file_name" -> a.str("file_name"))
    }
  }

  /** Settle one payment: reduce the bills, record TDS payable. Returns false if it was already final. */
  private def settle(c: Connection, tenant: String, pid: String, bankRef: Option[String]): Boolean =
    val st = Db.ps(c, "SELECT status, vendor_id FROM payments WHERE tenant_id=? AND payment_id=? FOR UPDATE", tenant, pid).executeQuery()
    if !st.next() then throw ToolError("payment_not_found", pid)
    if st.getString(1) == "settled" || st.getString(1) == "rejected" then return false
    val vendor = st.getString(2)
    Db.ps(c, "UPDATE payments SET status='settled', bank_ref=coalesce(?, bank_ref) WHERE payment_id=?", bankRef, pid).executeUpdate()
    for (bill, gross, tdsC, section) <- Db.rows(Db.ps(c, "SELECT bill_id, gross_cents, tds_cents, tds_section FROM payment_lines WHERE payment_id=?", pid).executeQuery())(
        r => (r.getString(1), r.getLong(2), r.getLong(3), Option(r.getString(4)))) do
      Db.ps(c, "UPDATE bills SET open_cents = open_cents - ?, status = CASE WHEN open_cents - ? = 0 THEN 'paid' ELSE status END WHERE bill_id=?", gross, gross, bill).executeUpdate()
      if tdsC > 0 then
        Db.ps(c, "INSERT INTO tds_payable(tenant_id, payment_id, vendor_id, bill_id, section, amount_cents) VALUES (?,?,?,?,?,?)",
          tenant, pid, vendor, bill, section.getOrElse("TDS"), tdsC).executeUpdate()
    true

  private def refreshRun(c: Connection, runId: String): String =
    val r = Db.ps(c, "SELECT count(*) FILTER (WHERE status='settled'), count(*) FILTER (WHERE status='rejected'), count(*) FROM payments WHERE run_id=?", runId).executeQuery()
    r.next()
    val s = if r.getInt(1) == r.getInt(3) then "settled" else if r.getInt(2) > 0 then "partly_failed" else "file_built"
    Db.ps(c, "UPDATE payment_runs SET status=? WHERE run_id=?", s, runId).executeUpdate()
    s

  val applyPaymentStatus: McpSyncTool = tool("apply_payment_status",
    "Apply the bank's pain.002 status report: settled payments (ACSC/ACCC) close their bills and record TDS payable; " +
      "rejected payments (RJCT) leave the bills open and raise a payment_rejected event with the reason; accepted ones wait. Idempotent.",
    schema("tenant_id" -> str, "original_message_id" -> str, "payments" -> arr(JMap.of("type", "object")))("tenant_id", "original_message_id", "payments")) { a =>
    Db.tx { c =>
      val results = a.list("payments").map { p =>
        val pid = p.str("end_to_end_id")
        val s = p.str("status")
        val outcome = s match
          case "ACSC" | "ACCC" => if settle(c, a.tenant, pid, p.strOpt("bank_ref")) then "settled" else "unchanged"
          case "RJCT" =>
            val n = Db.ps(c, "UPDATE payments SET status='rejected', reason_code=?, reason_text=? WHERE tenant_id=? AND payment_id=? AND status NOT IN ('settled','rejected')",
              p.strOpt("reason_code"), p.strOpt("reason_text"), a.tenant, pid).executeUpdate()
            if n > 0 then
              Db.ps(c, "INSERT INTO events(tenant_id, type, payload) VALUES (?, 'payment_rejected', ?::jsonb)", a.tenant,
                json.writeValueAsString(JMap.of("payment_id", pid, "reason_code", p.strOpt("reason_code").getOrElse(""), "reason_text", p.strOpt("reason_text").getOrElse("")))).executeUpdate()
              "rejected"
            else "unchanged"
          case "ACSP" | "ACCP" | "ACTC" | "ACWC" | "PDNG" =>
            Db.ps(c, "UPDATE payments SET status='accepted' WHERE tenant_id=? AND payment_id=? AND status='released'", a.tenant, pid).executeUpdate()
            "accepted"
          case other => throw ToolError("unknown_status", s"$pid: $other")
        jmap("payment_id" -> pid, "outcome" -> outcome)
      }
      val run = refreshRun(c, a.str("original_message_id"))
      jmap("run_id" -> a.str("original_message_id"), "run_status" -> run, "payments" -> results)
    }
  }

  val applyBankDebits: McpSyncTool = tool("apply_bank_debits",
    "Confirm AP payments from the bank statement (DBIT entries from bank-remittance/get_bank_items direction=DBIT), for banks that send no pain.002: " +
      "a debit whose end-to-end id or bank reference and amount match a released payment settles it. Unmatched debits are returned.",
    schema("tenant_id" -> str, "debits" -> arr(JMap.of("type", "object")))("tenant_id", "debits")) { a =>
    Db.tx { c =>
      val out = a.list("debits").map { d =>
        val ids = List(d.strOpt("end_to_end_id"), d.strOpt("bank_ref"), d.strOpt("utr")).flatten
        val hit = ids.view.flatMap { id =>
          val r = Db.ps(c, "SELECT payment_id, run_id FROM payments WHERE tenant_id=? AND (payment_id=? OR bank_ref=?) AND amount_cents=? AND currency=?",
            a.tenant, id, id, d.long("amount_cents"), d.str("currency")).executeQuery()
          if r.next() then Some((r.getString(1), r.getString(2))) else None
        }.headOption
        hit match
          case Some((pid, run)) =>
            val changed = settle(c, a.tenant, pid, d.strOpt("bank_ref"))
            refreshRun(c, run)
            jmap("bank_ref" -> d.strOpt("bank_ref"), "payment_id" -> pid, "outcome" -> (if changed then "settled" else "unchanged"))
          case None => jmap("bank_ref" -> d.strOpt("bank_ref"), "payment_id" -> None, "outcome" -> "unmatched")
      }
      jmap("tenant_id" -> a.tenant, "debits" -> out)
    }
  }

  val getPaymentAdvice: McpSyncTool = tool("get_payment_advice",
    "Data for one payment's remittance advice to the vendor (tenant, vendor, payment, bills with TDS), for documents/render_document doc_type=payment_advice. Read-only.",
    schema("tenant_id" -> str, "payment_id" -> str)("tenant_id", "payment_id")) { a =>
    Using.resource(Db.conn()) { c =>
      val p = Db.ps(c, "SELECT p.payment_id, p.bank_ref, r.released_at, p.rail, p.currency, p.amount_cents, v.name, v.account_no, v.bank_id, v.email, t.name, t.brand_color " +
        "FROM payments p JOIN payment_runs r USING (run_id) JOIN vendors v USING (vendor_id) JOIN tenants t ON t.tenant_id = p.tenant_id WHERE p.tenant_id=? AND p.payment_id=?",
        a.tenant, a.str("payment_id")).executeQuery()
      if !p.next() then throw ToolError("payment_not_found", a.str("payment_id"))
      val lines = Db.rows(Db.ps(c, "SELECT b.vendor_bill_no, b.bill_date, l.gross_cents, l.tds_cents, l.tds_section, l.other_deductions_cents, l.paid_cents " +
        "FROM payment_lines l JOIN bills b USING (bill_id) WHERE l.payment_id=? ORDER BY b.vendor_bill_no", a.str("payment_id")).executeQuery()) { r =>
        jmap("bill_no" -> r.getString(1), "bill_date" -> r.getDate(2).toString, "gross_cents" -> r.getLong(3), "tds_cents" -> r.getLong(4),
          "tds_section" -> Option(r.getString(5)), "other_deductions_cents" -> r.getLong(6), "paid_cents" -> r.getLong(7))
      }
      jmap("tenant" -> jmap("name" -> p.getString(11), "brand_color" -> p.getString(12)),
        "vendor" -> jmap("name" -> p.getString(7), "account" -> Option(p.getString(8)).getOrElse("UPI"), "ifsc" -> Option(p.getString(9)), "email" -> Option(p.getString(10))),
        "payment" -> jmap("end_to_end_id" -> p.getString(1), "utr" -> Option(p.getString(2)), "date" -> Option(p.getTimestamp(3)).map(_.toString.take(10)).getOrElse(""),
          "rail" -> p.getString(4), "currency" -> p.getString(5), "amount_cents" -> p.getLong(6)),
        "lines" -> lines)
    }
  }

  val all: List[McpSyncTool] = List(getPayablesDue, proposePaymentRun, releasePaymentRun, recordPaymentFile, applyPaymentStatus,
    applyBankDebits, getPaymentAdvice) ++ Templates.tools(Set("payment_advice"))

@main def runAp(): Unit = Tools.serve("erp-ap", "ERP accounts payable", ApTools.all)
