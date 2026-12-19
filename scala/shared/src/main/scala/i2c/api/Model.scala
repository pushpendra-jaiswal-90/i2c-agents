package i2c.api

import upickle.default.ReadWriter

/** The JSON contract between the Scala API (JVM) and the Scala.js client in the browser. Compiled into both, so a field
  * renamed here breaks the build on both sides instead of breaking the page at run time. Money is always integer minor
  * units (paise, cents) with its currency next to it. */

final case class ApiError(error: String, message: String) derives ReadWriter

final case class Tenant(id: String, name: String, country: String, baseCurrency: String, gstin: Option[String], product: String = "enterprise") derives ReadWriter

final case class Amount(currency: String, cents: Long) derives ReadWriter
final case class StatusCount(status: String, n: Int) derives ReadWriter

final case class Summary(
    tenant: Tenant,
    receipts: List[StatusCount],
    receivedByCurrency: List[Amount],
    openReceivables: List[Amount],
    tdsReceivable: List[Amount],
    deductionsOpen: List[Amount],
    billsDue: Int,
    payablesOpen: List[Amount],
    paymentRuns: List[StatusCount],
    tdsPayable: List[Amount],
    bankFiles: Int,
    customers: Int) derives ReadWriter

// ---------- AR: receipts (cases) ----------
final case class CaseRow(
    caseId: String, paymentRef: String, customerId: Option[String], currency: String, amountCents: Long,
    rail: Option[String], sourceFormat: Option[String], status: String, exceptionType: String, confidence: Double,
    updatedAt: String) derives ReadWriter

final case class Adjustment(reasonCode: String, amountCents: Long) derives ReadWriter
final case class Application(
    invoiceId: String, appliedCents: Long, deductionCents: Long, reasonCode: Option[String], matchMethod: String,
    bankChargesCents: Long, adjustments: List[Adjustment]) derives ReadWriter
final case class Approval(approver: String, currency: String, amountCents: Long, at: String) derives ReadWriter

final case class CaseDetail(
    row: CaseRow, applications: List[Application], unappliedCents: Long, notes: List[String], explanation: String,
    approvals: List[Approval]) derives ReadWriter

// ---------- AR: invoices ----------
final case class InvoiceRow(
    invoiceId: String, customerId: String, customerName: String, currency: String, amountCents: Long, openCents: Long,
    invoiceDate: String, dueDate: String, printable: Boolean) derives ReadWriter

// ---------- bank files ----------
final case class BankFile(name: String, bytes: Long, modified: String, format: String) derives ReadWriter

// ---------- AP ----------
final case class BillRow(
    billId: String, vendorId: String, vendorName: String, vendorBillNo: String, dueDate: String, currency: String,
    grossCents: Long, openCents: Long, status: String, bankVerified: Boolean) derives ReadWriter

final case class PaymentRow(
    paymentId: String, vendorId: String, vendorName: String, rail: String, currency: String, amountCents: Long,
    tdsCents: Long, status: String, bankRef: Option[String], reasonText: Option[String]) derives ReadWriter

final case class RunRow(
    runId: String, status: String, currency: String, totalCents: Long, createdAt: String, fileName: Option[String],
    approvedBy: Option[String], payments: List[PaymentRow]) derives ReadWriter

// ---------- templates ----------
final case class TemplateVersion(version: Int, active: Boolean, createdBy: String, createdAt: String) derives ReadWriter
final case class TemplateInfo(docType: String, activeVersion: Option[Int], body: String, isDefault: Boolean,
                              versions: List[TemplateVersion]) derives ReadWriter

// ---------- requests and results ----------
final case class ApproveRequest(approver: String) derives ReadWriter
final case class ProposeRequest(asOf: String, executionDate: String) derives ReadWriter
final case class ReleaseRequest(executionDate: String) derives ReadWriter
final case class TemplateDraft(body: String) derives ReadWriter
final case class TemplateSave(body: String, author: String) derives ReadWriter
final case class UploadRequest(name: String, content: String, by: Option[String] = None) derives ReadWriter

/** What an agent run printed, line by line, and whether it finished. */
final case class ActionResult(ok: Boolean, log: List[String], error: Option[String]) derives ReadWriter
final case class Preview(valid: Boolean, html: Option[String], message: Option[String]) derives ReadWriter
final case class Html(html: String) derives ReadWriter

object Rules:
  val docTypes: List[String] = List("invoice", "credit_note", "debit_note", "payment_advice")
  /** Bank file names accepted for upload: no paths, no hidden files. */
  def validFileName(n: String): Boolean = n.matches("""[A-Za-z0-9][A-Za-z0-9._-]{0,120}""")
  def validApprover(n: String): Boolean = n.trim.length >= 2 && n.trim.length <= 80
  val maxUploadBytes: Int = 5 * 1024 * 1024

/** The format the bank-remittance server will read a file as, from its name (same rules as the Rust sniffer's extensions). */
object Formats:
  def guess(name: String): String =
    val n = name.toLowerCase
    if n.endsWith(".bai") || n.endsWith(".bai2") then "BAI2"
    else if n.endsWith(".820") then "EDI 820"
    else if n.endsWith(".xml") then "ISO 20022 (camt)"
    else if n.endsWith(".sta") || n.endsWith(".mt940") || n.endsWith(".940") then "SWIFT MT940/942"
    else if n.endsWith(".fin") || n.endsWith(".mt103") then "SWIFT MT103"
    else if n.endsWith(".upi.json") || n.endsWith(".json") then "UPI notifications"
    else if n.endsWith(".csv") || n.endsWith(".tsv") || n.endsWith(".txt") then "Bank CSV/TSV"
    else "unknown"

/** Display rules shared by the API (logs, explanations) and the browser. */
object Money:
  private val symbols = Map("INR" -> "₹", "USD" -> "$", "EUR" -> "€", "GBP" -> "£")
  private val zeroDecimal = Set("JPY", "KRW", "VND")

  /** Indian grouping (12,34,56,789.00) for rupees, thousands grouping for everything else. */
  def format(minor: Long, currency: String): String =
    val sign = if minor < 0 then "-" else ""
    val a = math.abs(minor)
    val (whole, frac) = if zeroDecimal(currency) then (a.toString, "") else ((a / 100).toString, f".${a % 100}%02d")
    val grouped =
      if currency == "INR" && whole.length > 3 then
        whole.dropRight(3).reverse.grouped(2).map(_.reverse).toList.reverse.mkString(",") + "," + whole.takeRight(3)
      else whole.reverse.grouped(3).map(_.reverse).toList.reverse.mkString(",")
    sign + symbols.get(currency).map(s => s"$s$grouped$frac").getOrElse(s"$currency $grouped$frac")

  /** Short form for dashboards: ₹3.22 Cr, ₹4.13 L, $1.89M. */
  def short(minor: Long, currency: String): String =
    val units = math.abs(minor) / 100.0
    val sign = if minor < 0 then "-" else ""
    val sym = symbols.getOrElse(currency, currency + " ")
    def fmt(d: Double) = { val s = f"$d%.2f"; s.stripSuffix(".00") }
    if currency == "INR" then
      if units >= 1e7 then s"$sign$sym${fmt(units / 1e7)} Cr" else if units >= 1e5 then s"$sign$sym${fmt(units / 1e5)} L" else format(minor, currency)
    else if units >= 1e6 then s"$sign$sym${fmt(units / 1e6)}M" else if units >= 1e4 then s"$sign$sym${fmt(units / 1e3)}K" else format(minor, currency)

object Labels:
  val exception: Map[String, String] = Map(
    "clean" -> "Clean match", "short_pay" -> "Short pay (deduction)", "partial" -> "Partial payment",
    "tds_withheld" -> "TDS withheld", "bank_charges" -> "Bank charges in transit", "overpayment" -> "Overpayment",
    "no_remittance" -> "No remittance", "unmatched" -> "Unmatched", "unknown_payer" -> "Unknown payer",
    "transposed_ref" -> "Transposed reference")
  val status: Map[String, String] = Map(
    "posted" -> "Posted", "needs_review" -> "Needs review", "awaiting_approval" -> "Awaiting approval", "suggested" -> "Suggested: confirm",
    "no_payments" -> "No payments in it", "duplicate" -> "Duplicate", "baseline" -> "Already in inbox", "unmatched_case" -> "Not processed yet",
    "draft" -> "Draft", "released" -> "Released", "file_built" -> "File sent to bank", "settled" -> "Settled",
    "partly_failed" -> "Partly failed", "rejected" -> "Rejected", "accepted" -> "Accepted", "proposed" -> "Proposed",
    "approved" -> "Approved", "paid" -> "Paid", "on_hold" -> "On hold", "open" -> "Open",
    "pending_credit" -> "Waiting for credit check", "approved_with_conditions" -> "Approved with conditions", "held" -> "Credit hold",
    "prepay_requested" -> "Prepayment asked", "invoiced" -> "Invoiced", "approve" -> "Approve", "approve_with_conditions" -> "Approve with conditions",
    "hold" -> "Hold", "prepay" -> "Ask for prepayment", "high" -> "High", "medium" -> "Medium", "low" -> "Low", "critical" -> "Critical",
    "compliance_review" -> "Compliance review", "partially_paid" -> "Partly paid", "expired" -> "Expired", "cancelled" -> "Cancelled",
    "refunded" -> "Refunded", "none" -> "Not paid yet", "pending" -> "At the processor", "in_bank" -> "In our bank", "processed" -> "Paid out by processor",
    "captured" -> "Captured", "failed" -> "Failed", "not_posted" -> "Not posted", "available" -> "Available", "needs_license" -> "Only under a license",
    "prohibited" -> "Prohibited", "unavailable" -> "Not possible", "clear" -> "Clear")
  /** good | warn | bad | neutral: the colour of a status badge. */
  def tone(status: String): String = status match
    case "posted" | "settled" | "paid" | "accepted" | "approved" | "approve" | "low" | "invoiced" | "in_bank" | "available" | "clear" | "captured" => "good"
    case "compliance_review" | "partially_paid" | "pending" | "processed" | "needs_license" | "expired" => "warn"
    case "prohibited" | "failed" | "refunded" => "bad"
    case "awaiting_approval" | "suggested" | "draft" | "needs_review" | "partly_failed" | "on_hold" | "approved_with_conditions" | "approve_with_conditions"
       | "pending_credit" | "prepay_requested" | "prepay" | "medium" => "warn"
    case "rejected" | "held" | "hold" | "high" | "critical" => "bad"
    case _ => "neutral"
  def docType(d: String): String = d match
    case "invoice" => "Invoice"
    case "credit_note" => "Credit note"
    case "debit_note" => "Debit note"
    case "payment_advice" => "Payment advice"
    case other => other

/** Identifier checks used by onboarding, in the browser (Scala.js) and on the server alike. The Rust validators check
  * bank identifiers again before any payment file is built. */
object Validate:
  private val gstChars = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"
  /** The 15th character of a GSTIN, from the first 14 (GSTN's mod-36 check). */
  def gstinCheckChar(first14: String): Char =
    val sum = first14.zipWithIndex.map { (ch, i) =>
      val p = gstChars.indexOf(ch) * (if i % 2 == 0 then 1 else 2)
      p / 36 + p % 36
    }.sum
    gstChars((36 - sum % 36) % 36)
  def gstin(s: String): Boolean =
    s.matches("""[0-3][0-9][A-Z]{5}[0-9]{4}[A-Z][1-9A-Z]Z[0-9A-Z]""") && gstinCheckChar(s.take(14)) == s(14)
  def pan(s: String): Boolean = s.matches("""[A-Z]{3}[ABCFGHLJPT][A-Z][0-9]{4}[A-Z]""")
  def ifsc(s: String): Boolean = s.matches("""[A-Z]{4}0[A-Z0-9]{6}""")
  def bic(s: String): Boolean = s.matches("""[A-Z]{4}[A-Z]{2}[A-Z0-9]{2}([A-Z0-9]{3})?""")
  def vpa(s: String): Boolean = s.matches("""[a-zA-Z0-9.\-_]{2,256}@[a-zA-Z][a-zA-Z0-9]{1,63}""")
  def accountNo(s: String): Boolean = s.matches("""[0-9A-Z]{6,34}""")
  def email(s: String): Boolean = s.matches("""[^@\s]+@[^@\s]+\.[^@\s]+""")
  def tenantId(s: String): Boolean = s.matches("""[a-z][a-z0-9-]{1,30}""")
  def currency(s: String): Boolean = s.matches("""[A-Z]{3}""")
  def stateCode(s: String): Boolean = s.matches("""[0-3][0-9]""")

/** A small RFC 4180 CSV reader (quoted fields, doubled quotes, commas and newlines inside quotes), for imports. */
object Csv:
  def parse(text: String): List[List[String]] =
    val rows = List.newBuilder[List[String]]
    var row = List.newBuilder[String]
    val f = new StringBuilder
    var i = 0
    var quoted = false
    var any = false
    val n = text.length
    def endField(): Unit = { row += f.toString.trim; f.clear(); any = true }
    def endRow(): Unit = { endField(); val r = row.result(); if r.exists(_.nonEmpty) then rows += r; row = List.newBuilder[String]; any = false }
    while i < n do
      val c = text(i)
      if quoted then
        if c == '"' then
          if i + 1 < n && text(i + 1) == '"' then { f += '"'; i += 1 } else quoted = false
        else f += c
      else c match
        case '"' => quoted = true
        case ',' => endField()
        case '\r' => ()
        case '\n' => endRow()
        case other => f += other
      i += 1
    if f.nonEmpty || any then endRow()
    rows.result()

  /** Rows as maps keyed by the lower-cased header. */
  def records(text: String): (List[String], List[Map[String, String]]) =
    parse(text) match
      case header :: rest =>
        val h = header.map(_.toLowerCase.trim)
        (h, rest.map(r => h.zipAll(r, "", "").toMap))
      case Nil => (Nil, Nil)

// ---------- needs attention ----------
/** One thing someone should act on. `severity` is critical | high | medium; `link` is a console path within the tenant. */
final case class AttentionItem(kind: String, severity: String, title: String, detail: String, currency: Option[String],
                               amountCents: Long, ageDays: Option[Int], link: String) derives ReadWriter
final case class AttentionGroup(kind: String, label: String, severity: String, count: Int, amounts: List[Amount], link: String) derives ReadWriter
final case class Attention(tenant: Tenant, asOf: String, groups: List[AttentionGroup], items: List[AttentionItem],
                           scoredAt: Option[String]) derives ReadWriter

// ---------- customers: churn and credit risk ----------
final case class Signal(code: String, detail: String, weight: Double) derives ReadWriter
final case class CustomerRow(
    customerId: String, name: String, segment: Option[String], city: String, currency: String,
    churnScore: Option[Double], churnBand: Option[String], creditScore: Option[Double], creditBand: Option[String],
    revenue12mCents: Long, exposureCents: Long, creditLimitCents: Option[Long], topSignal: Option[String],
    pendingOrders: Int) derives ReadWriter
final case class CustomerPage(rows: List[CustomerRow], total: Int, churnBands: List[StatusCount], creditBands: List[StatusCount],
                              revenueAtRisk: List[Amount], scoredAt: Option[String]) derives ReadWriter
final case class OrderDecision(decision: String, orderCents: Long, exposureAfterCents: Long, creditLimitCents: Option[Long],
                               headroomCents: Option[Long], creditScore: Double, creditBand: String, reasons: List[String],
                               conditions: List[String]) derives ReadWriter
final case class OrderRow(orderId: String, customerId: String, customerName: String, orderDate: String, currency: String,
                          amountCents: Long, status: String, decision: Option[OrderDecision], decidedBy: Option[String],
                          decidedAt: Option[String]) derives ReadWriter
final case class CustomerDetail(
    row: CustomerRow, churnSignals: List[Signal], creditSignals: List[Signal], actions: List[String],
    monthlyOrdersCents: List[Long], daysSinceLastOrder: Option[Long], medianOrderGapDays: Option[Double],
    daysToPayRecent: Option[Double], daysToPayPrior: Option[Double], openCents: Long, overdueCents: Long, overdue60Cents: Long,
    orders: List[OrderRow], openInvoices: List[InvoiceRow]) derives ReadWriter
final case class CheckOrderRequest(customerId: String, amountCents: Long) derives ReadWriter
final case class OrderOverride(status: String, person: String) derives ReadWriter

// ---------- onboarding ----------
final case class NewTenant(id: String, name: String, country: String, baseCurrency: String, gstin: Option[String], pan: Option[String],
                           addressLine1: String, city: String, pin: String, stateCode: Option[String], upiVpa: Option[String],
                           invoiceTerms: String) derives ReadWriter
final case class NewBankAccount(accountId: String, bankName: String, accountNo: String, bankId: String, currency: String,
                                channel: String, defaultForPayments: Boolean) derives ReadWriter
final case class ImportRequest(kind: String, csv: String) derives ReadWriter
final case class RowError(line: Int, field: String, message: String) derives ReadWriter
final case class ImportResult(kind: String, accepted: Int, errors: List[RowError], message: String) derives ReadWriter
final case class OnboardingStatus(tenant: Tenant, bankAccounts: Int, customers: Int, invoices: Int, vendors: Int, bills: Int,
                                  scored: Int, steps: List[StatusCount]) derives ReadWriter

object Risk:
  val decisions: List[String] = List("approve", "approve_with_conditions", "hold", "prepay")
  /** Order statuses a person may set by hand: release a held order, ask for prepayment, or hold it. */
  val overrideTo: List[String] = List("approved", "approved_with_conditions", "held", "prepay_requested")
  def bandRank(b: String): Int = b match { case "high" => 0; case "medium" => 1; case "low" => 2; case _ => 3 }

/** CSV imports for onboarding. The browser runs exactly these checks to preview a file before upload, and the API runs them
  * again before writing anything, so what the preview accepts is what the import accepts. */
object Import:
  val kinds: List[String] = List("customers", "invoices", "vendors", "bills")
  val columns: Map[String, List[String]] = Map(
    "customers" -> List("customer_id", "name", "gstin", "city", "pin", "state_code", "email", "segment", "credit_limit", "virtual_account", "vpa", "tds_rates_bps"),
    "invoices" -> List("invoice_id", "customer_id", "invoice_date", "due_date", "amount", "taxable", "open_amount", "currency"),
    "vendors" -> List("vendor_id", "name", "pan", "gstin", "account_no", "ifsc_or_bic", "vpa", "tds_section", "tds_rate_bps", "email", "currency"),
    "bills" -> List("bill_id", "vendor_id", "vendor_bill_no", "bill_date", "due_date", "gross", "taxable", "currency"))
  val required: Map[String, Set[String]] = Map(
    "customers" -> Set("customer_id", "name"),
    "invoices" -> Set("invoice_id", "customer_id", "invoice_date", "due_date", "amount"),
    "vendors" -> Set("vendor_id", "name"),
    "bills" -> Set("bill_id", "vendor_id", "vendor_bill_no", "bill_date", "due_date", "gross"))
  val samples: Map[String, String] = Map(
    "customers" -> "customer_id,name,gstin,city,pin,email,segment,credit_limit,virtual_account,vpa,tds_rates_bps\nC001,Sharma Traders,27AAPFU0939F1ZV,Mumbai,400001,ap@sharma.example,distributor,\"25,00,000\",ACMEVA0001,sharma@okhdfcbank,10\n",
    "invoices" -> "invoice_id,customer_id,invoice_date,due_date,amount,taxable,open_amount\nINV-0001,C001,2026-11-20,2026-12-20,\"1,18,000.00\",\"1,00,000.00\",\"1,18,000.00\"\n",
    "vendors" -> "vendor_id,name,pan,gstin,account_no,ifsc_or_bic,vpa,tds_section,tds_rate_bps,email\nV001,Rao Packaging,AAPFU0939F,,50100012345678,HDFC0000123,,194C,200,billing@rao.example\n",
    "bills" -> "bill_id,vendor_id,vendor_bill_no,bill_date,due_date,gross,taxable\nB-0001,V001,RP/26/118,2026-12-01,2026-12-31,\"59,000.00\",\"50,000.00\"\n")
  val segments: Set[String] = Set("distributor", "modern_trade", "quick_commerce", "general_trade", "export", "institutional", "ecommerce", "other")
  val tdsSections: Set[String] = Set("194C", "194J", "194Q", "194I", "194H", "194A", "195")
  val channels: List[String] = List("upload", "h2h_sftp", "bank_api", "swift_service_bureau", "account_aggregator")

  /** "1,23,456.78" or "123456.7" in major units to minor units; None if it is not a plain amount. */
  def money(s: String): Option[Long] =
    val t = s.replace(",", "").replace("₹", "").replace("$", "").trim
    if !t.matches("""-?[0-9]{1,15}(\.[0-9]{1,2})?""") then None
    else
      val neg = t.startsWith("-")
      val u = t.stripPrefix("-")
      val (w, f) = u.split('.') match { case Array(a) => (a, "0"); case Array(a, b) => (a, b.padTo(2, '0')); case _ => ("0", "0") }
      Some((w.toLong * 100 + f.toLong) * (if neg then -1 else 1))

  /** YYYY-MM-DD or DD/MM/YYYY (Indian order) to ISO; None for anything else or a date that does not exist. */
  def date(s: String): Option[String] =
    val t = s.trim
    val parts =
      if t.matches("""\d{4}-\d{2}-\d{2}""") then Some((t.take(4).toInt, t.slice(5, 7).toInt, t.slice(8, 10).toInt))
      else if t.matches("""\d{1,2}/\d{1,2}/\d{4}""") then { val a = t.split('/'); Some((a(2).toInt, a(1).toInt, a(0).toInt)) }
      else None
    parts.filter { (y, m, d) =>
      val leap = (y % 4 == 0 && y % 100 != 0) || y % 400 == 0
      val dim = Array(31, if leap then 29 else 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31)
      y >= 2000 && y <= 2100 && m >= 1 && m <= 12 && d >= 1 && d <= dim(m - 1)
    }.map((y, m, d) => f"$y%04d-$m%02d-$d%02d")

  private val idPattern = """[A-Za-z0-9][A-Za-z0-9/_.-]{0,40}"""

  /** Check a CSV of `kind`. `known` holds ids that already exist (for invoices: customer ids; for bills: vendor ids), so
    * references can be checked in the browser too. Returns the parsed rows (only when there are no errors) and the errors. */
  def check(kind: String, text: String, baseCurrency: String, known: Set[String]): (List[Map[String, String]], List[RowError]) =
    val (header, recs) = Csv.records(text)
    val errs = List.newBuilder[RowError]
    if !kinds.contains(kind) then return (Nil, List(RowError(0, "kind", s"unknown import $kind")))
    val missing = required(kind) -- header.toSet
    if header.isEmpty then return (Nil, List(RowError(1, "", "the file is empty")))
    if missing.nonEmpty then return (Nil, List(RowError(1, missing.toList.sorted.mkString(", "), "required column missing")))
    val unknown = header.filterNot(h => h.isEmpty || columns(kind).contains(h))
    if unknown.nonEmpty then errs += RowError(1, unknown.mkString(", "), s"unknown column (expected ${columns(kind).mkString(", ")})")
    if recs.isEmpty then errs += RowError(2, "", "no rows after the header")
    if recs.size > 50000 then errs += RowError(0, "", s"${recs.size} rows: split the file into parts of 50,000 rows or fewer")
    val seen = scala.collection.mutable.Set.empty[String]
    val idCol = columns(kind).head
    recs.zipWithIndex.foreach { (r, i) =>
      val line = i + 2
      def v(k: String) = r.getOrElse(k, "").trim
      def err(f: String, m: String) = errs += RowError(line, f, m)
      required(kind).foreach(k => if v(k).isEmpty then err(k, "required"))
      val id = v(idCol)
      if id.nonEmpty && !id.matches(idPattern) then err(idCol, "use letters, digits and / _ . - (up to 41 characters)")
      if id.nonEmpty && !seen.add(id) then err(idCol, s"$id appears twice in this file")
      def amount(k: String, positive: Boolean = true) =
        if v(k).nonEmpty then money(v(k)) match
          case None => err(k, s"'${v(k)}' is not an amount")
          case Some(c) if positive && c <= 0 => err(k, "must be more than zero")
          case Some(c) if c < 0 => err(k, "cannot be negative")
          case _ => ()
      def ccy() = if v("currency").nonEmpty && !Validate.currency(v("currency").toUpperCase) then err("currency", "use a 3-letter code such as INR")
      kind match
        case "customers" =>
          if v("gstin").nonEmpty && !Validate.gstin(v("gstin").toUpperCase) then err("gstin", s"'${v("gstin")}' is not a valid GSTIN (format or check digit)")
          if v("state_code").nonEmpty && !Validate.stateCode(v("state_code")) then err("state_code", "two digits, e.g. 27 for Maharashtra")
          if v("pin").nonEmpty && baseCurrency == "INR" && !v("pin").matches("""[1-9][0-9]{5}""") then err("pin", "six digits")
          if v("email").nonEmpty && !Validate.email(v("email")) then err("email", "not an email address")
          if v("segment").nonEmpty && !segments.contains(v("segment").toLowerCase) then err("segment", s"one of ${segments.toList.sorted.mkString(", ")}")
          amount("credit_limit", positive = false)
          if v("vpa").nonEmpty && !Validate.vpa(v("vpa")) then err("vpa", "not a UPI address (name@bank)")
          if v("virtual_account").nonEmpty && !Validate.accountNo(v("virtual_account").toUpperCase) then err("virtual_account", "6 to 34 letters or digits")
          if v("tds_rates_bps").nonEmpty && !v("tds_rates_bps").matches("""\d{1,4}(;\d{1,4})*""") then err("tds_rates_bps", "basis points separated by ; e.g. 10;200")
        case "invoices" =>
          if v("customer_id").nonEmpty && known.nonEmpty && !known.contains(v("customer_id")) then err("customer_id", s"no customer ${v("customer_id")}: import customers first")
          val d1 = if v("invoice_date").nonEmpty then Import.date(v("invoice_date")) else None
          val d2 = if v("due_date").nonEmpty then Import.date(v("due_date")) else None
          if v("invoice_date").nonEmpty && d1.isEmpty then err("invoice_date", "use YYYY-MM-DD or DD/MM/YYYY")
          if v("due_date").nonEmpty && d2.isEmpty then err("due_date", "use YYYY-MM-DD or DD/MM/YYYY")
          for a <- d1; b <- d2 if b < a do err("due_date", "is before the invoice date")
          amount("amount"); amount("taxable"); amount("open_amount", positive = false); ccy()
          for a <- money(v("amount")); o <- money(v("open_amount")) if o > a do err("open_amount", "more than the invoice amount")
          for a <- money(v("amount")); t <- money(v("taxable")) if t > a do err("taxable", "more than the invoice amount")
        case "vendors" =>
          if v("pan").nonEmpty && !Validate.pan(v("pan").toUpperCase) then err("pan", s"'${v("pan")}' is not a valid PAN")
          if v("gstin").nonEmpty && !Validate.gstin(v("gstin").toUpperCase) then err("gstin", s"'${v("gstin")}' is not a valid GSTIN (format or check digit)")
          if v("gstin").nonEmpty && v("pan").nonEmpty && v("gstin").toUpperCase.slice(2, 12) != v("pan").toUpperCase then err("gstin", "the PAN inside the GSTIN does not match the PAN column")
          if v("account_no").nonEmpty && !Validate.accountNo(v("account_no").toUpperCase.replace(" ", "")) then err("account_no", "6 to 34 letters or digits")
          val bank = v("ifsc_or_bic").toUpperCase
          if bank.nonEmpty && !Validate.ifsc(bank) && !Validate.bic(bank) then err("ifsc_or_bic", s"'$bank' is neither an IFSC nor a BIC")
          if v("account_no").nonEmpty && bank.isEmpty then err("ifsc_or_bic", "needed with an account number")
          if v("account_no").isEmpty && v("vpa").isEmpty then err("account_no", "give a bank account or a UPI address, or the vendor cannot be paid")
          if v("vpa").nonEmpty && !Validate.vpa(v("vpa")) then err("vpa", "not a UPI address (name@bank)")
          if v("tds_section").nonEmpty && !tdsSections.contains(v("tds_section").toUpperCase) then err("tds_section", s"one of ${tdsSections.toList.sorted.mkString(", ")}")
          if v("tds_rate_bps").nonEmpty && !v("tds_rate_bps").matches("""\d{1,4}""") then err("tds_rate_bps", "basis points, e.g. 200 for 2%")
          if v("email").nonEmpty && !Validate.email(v("email")) then err("email", "not an email address")
          ccy()
        case "bills" =>
          if v("vendor_id").nonEmpty && known.nonEmpty && !known.contains(v("vendor_id")) then err("vendor_id", s"no vendor ${v("vendor_id")}: import vendors first")
          val d1 = if v("bill_date").nonEmpty then Import.date(v("bill_date")) else None
          val d2 = if v("due_date").nonEmpty then Import.date(v("due_date")) else None
          if v("bill_date").nonEmpty && d1.isEmpty then err("bill_date", "use YYYY-MM-DD or DD/MM/YYYY")
          if v("due_date").nonEmpty && d2.isEmpty then err("due_date", "use YYYY-MM-DD or DD/MM/YYYY")
          for a <- d1; b <- d2 if b < a do err("due_date", "is before the bill date")
          amount("gross"); amount("taxable"); ccy()
          for a <- money(v("gross")); t <- money(v("taxable")) if t > a do err("taxable", "more than the gross amount")
        case _ => ()
    }
    val all = errs.result()
    (if all.isEmpty then recs else Nil, all)

  def checkTenant(t: NewTenant): List[RowError] =
    val e = List.newBuilder[RowError]
    def err(f: String, m: String) = e += RowError(0, f, m)
    if !Validate.tenantId(t.id) then err("id", "lower-case letters, digits and dashes, starting with a letter (2-31 characters)")
    if t.name.trim.length < 2 then err("name", "required")
    if !t.country.matches("[A-Z]{2}") then err("country", "two-letter country code, e.g. IN")
    if !Validate.currency(t.baseCurrency) then err("baseCurrency", "three-letter currency code, e.g. INR")
    if t.country == "IN" then
      t.gstin.filter(_.nonEmpty).foreach(g => if !Validate.gstin(g) then err("gstin", "not a valid GSTIN (format or check digit)"))
      t.pan.filter(_.nonEmpty).foreach(p => if !Validate.pan(p) then err("pan", "not a valid PAN"))
      for g <- t.gstin.filter(_.nonEmpty); p <- t.pan.filter(_.nonEmpty) if g.slice(2, 12) != p do err("pan", "does not match the PAN inside the GSTIN")
      if t.pin.nonEmpty && !t.pin.matches("""[1-9][0-9]{5}""") then err("pin", "six digits")
    t.stateCode.filter(_.nonEmpty).foreach(s => if !Validate.stateCode(s) then err("stateCode", "two digits"))
    t.upiVpa.filter(_.nonEmpty).foreach(v => if !Validate.vpa(v) then err("upiVpa", "not a UPI address (name@bank)"))
    e.result()

  def checkBank(b: NewBankAccount): List[RowError] =
    val e = List.newBuilder[RowError]
    def err(f: String, m: String) = e += RowError(0, f, m)
    if !b.accountId.matches("""[a-z0-9][a-z0-9-]{1,40}""") then err("accountId", "a short name such as hdfc-current (lower-case, digits, dashes)")
    if b.bankName.trim.length < 2 then err("bankName", "required")
    if !Validate.accountNo(b.accountNo.replace(" ", "").toUpperCase) then err("accountNo", "6 to 34 letters or digits")
    if !Validate.ifsc(b.bankId) && !Validate.bic(b.bankId) then err("bankId", "an IFSC (HDFC0001234) or a BIC (HDFCINBB)")
    if !Validate.currency(b.currency) then err("currency", "three-letter code")
    if !channels.contains(b.channel) then err("channel", s"one of ${channels.mkString(", ")}")
    e.result()

// ---------- admin (cross-tenant; every call needs the admin token) ----------
final case class TenantOverview(tenant: Tenant, customers: Int, invoices: Int, openReceivables: List[Amount], receipts: List[StatusCount],
                                ordersWaiting: Int, critical: Int, high: Int, scoredAt: Option[String], lastActivity: Option[String],
                                bankAccounts: Int) derives ReadWriter
final case class ServiceStatus(name: String, url: String, up: Boolean, detail: String, latencyMs: Long) derives ReadWriter
final case class Health(services: List[ServiceStatus], checkedAt: String) derives ReadWriter
/** allow: tools the agent may call. alwaysApprove: of those, the ones that always need a named approver;
  * aboveThreshold: the ones that need one when the amount reaches the currency's threshold. */
final case class AgentPolicy(agent: String, allow: List[String], alwaysApprove: List[String], aboveThreshold: List[String]) derives ReadWriter
final case class PolicyView(thresholds: List[Amount], agents: List[AgentPolicy], source: String) derives ReadWriter
final case class TraceRow(id: Long, at: String, runId: Option[String], agent: Option[String], tenantId: Option[String], server: String,
                          tool: Option[String], decision: String, reason: Option[String], httpStatus: Option[Int], latencyMs: Option[Int],
                          arguments: Option[String]) derives ReadWriter
final case class AgentActivity(agent: String, tenantId: String, calls: Int, blocked: Int, approvalHolds: Int, errors: Int,
                               avgMs: Double, p95Ms: Double, lastAt: String) derives ReadWriter
final case class ApprovalRow(subject: String, approver: String, currency: String, amountCents: Long, at: String) derives ReadWriter
final case class SynthRequest(tenant: String, customers: Int, months: Int, receipts: Int, seed: Long) derives ReadWriter

object Admin:
  /** Synthetic data replaces the named tenant wholesale, so it may only ever target a tenant id starting with synth-. */
  def validSynthTenant(t: String): Boolean = t.startsWith("synth-") && Validate.tenantId(t)
  def checkSynth(r: SynthRequest): List[String] =
    List(
      Option.when(!validSynthTenant(r.tenant))("tenant must start with synth- (it is replaced wholesale)"),
      Option.when(r.customers < 10 || r.customers > 20000)("customers: 10 to 20,000"),
      Option.when(r.months < 3 || r.months > 36)("months: 3 to 36"),
      Option.when(r.receipts < 0 || r.receipts > 10000)("receipts: 0 to 10,000")).flatten

// ---------- payment detection ----------
/** Auto mode for one tenant: with autoPost on, matches of an auto-post type at or above minConfidence post without a
  * person (large amounts still need a named approver). watchInbox: files landing in the inbox are picked up by themselves. */
final case class AutoMode(autoPost: Boolean, minConfidence: Double, watchInbox: Boolean, updatedBy: Option[String], updatedAt: String) derives ReadWriter
final case class AutoModeChange(autoPost: Option[Boolean], minConfidence: Option[Double], watchInbox: Option[Boolean], by: String) derives ReadWriter

/** A source of payments: a UPI provider's or a bank's webhook, SWIFT, an SFTP drop, console uploads. */
final case class Channel(channelId: String, kind: String, profile: Option[String], signature: String, enabled: Boolean,
                         webhookPath: Option[String], createdBy: String, createdAt: String) derives ReadWriter
final case class ChannelSecret(channelId: String, signature: String, secret: String, howToSign: String) derives ReadWriter
final case class SecretRequest(by: String) derives ReadWriter

/** One message received: a webhook body, an uploaded or dropped file. */
final case class IntakeMessage(id: Long, receivedAt: String, channel: String, fileName: Option[String], bytes: Int, format: Option[String],
                               profile: Option[String], status: String, payments: Int, error: Option[String]) derives ReadWriter

/** One payment, counted once however many sources reported it, with what cash application did with it. */
final case class DetectedPayment(paymentRef: String, currency: String, amountCents: Long, rail: Option[String], payer: Option[String],
                                 firstChannel: String, firstFormat: Option[String], detectedAt: String, sources: List[String],
                                 confirmedByStatement: Boolean, caseId: Option[String], caseStatus: Option[String],
                                 exceptionType: Option[String], confidence: Option[Double], customerId: Option[String]) derives ReadWriter

final case class IntakeOverview(settings: AutoMode, channels: List[Channel], messages: List[IntakeMessage], payments: List[DetectedPayment],
                                caseStatus: List[StatusCount]) derives ReadWriter

final case class DetectedItem(paymentRef: String, currency: String, amountCents: Long, rail: String, payer: Option[String]) derives ReadWriter
/** The answer to a webhook or an upload: what was read and how many payments it carried. */
final case class IntakeResult(messageId: Long, status: String, format: Option[String], profile: Option[String], detected: String,
                              payments: List[DetectedItem], error: Option[String]) derives ReadWriter

/** One line of the audit trail. details/before/after are JSON text. */
final case class AuditRow(id: Long, at: String, tenant: Option[String], actor: String, action: String, subject: Option[String],
                          details: String, before: Option[String], after: Option[String]) derives ReadWriter

object Detection:
  val minThreshold = 0.5
  val maxThreshold = 1.0
  def checkChange(c: AutoModeChange): List[String] =
    List(
      Option.when(c.by.trim.length < 2)("Say who is making the change."),
      c.minConfidence.filter(x => x < minThreshold || x > maxThreshold).map(_ => "The confidence threshold must be between 0.50 and 1.00.")
    ).flatten
  val actionLabels: Map[String, String] = Map(
    "intake.received" -> "Received", "intake.rejected" -> "Rejected (could not read)", "intake.duplicate" -> "Duplicate delivery ignored",
    "intake.signature_failed" -> "Signature check failed", "intake.baseline" -> "Inbox baseline", "payment.detected" -> "Payment detected",
    "payment.seen_again" -> "Same payment from another source", "cash.posted" -> "Posted automatically", "cash.held_for_approval" -> "Held for approval",
    "cash.suggested" -> "Suggested (auto mode off)", "cash.needs_review" -> "Needs review", "cash.approved" -> "Approved",
    "cash.posted_after_approval" -> "Posted after approval", "cash.confirmed" -> "Confirmed by a person", "settings.changed" -> "Auto mode changed",
    "channel.secret_rotated" -> "Webhook secret rotated", "detect.run" -> "Detection run", "detect.failed" -> "Detection run failed",
    "seed.reset" -> "Demo data reset", "cash.resume_failed" -> "Posting after approval failed")

// Private receivables marketplace. Currency and balances always come from the invoice.
final case class MarketOffer(id: String, funder: String, amount: Long, validThrough: String, repayment: String, expired: Boolean) derives ReadWriter
final case class MarketAsset(ref: String, party: String, currency: String, balance: Long, due: String) derives ReadWriter
final case class MarketListing(id: String, kind: String, asset: MarketAsset, status: String, selected: String, offers: List[MarketOffer]) derives ReadWriter
final case class PublishListing(kind: String, ref: String, balance: Long) derives ReadWriter
final case class InviteFunder(funder: String) derives ReadWriter
final case class MarketResult(id: String) derives ReadWriter
final case class QuoteWindow(kind: String, currency: String, balance: Long, due: String, today: String) derives ReadWriter
final case class QuoteTerms(amount: Long, validThrough: String, repayment: String) derives ReadWriter
final case class ServiceProfile(provider: String, category: String, contact: String, pricing: String) derives ReadWriter
final case class ServiceEntry(id: String, profile: ServiceProfile, shortlisted: Boolean) derives ReadWriter

// Receivables follow-up and invoice-scoped AP replies
final case class APContact(customer: String, contact: String, email: String, phone: String, whatsappOk: Boolean) derives ReadWriter
final case class ReminderRequest(invoice: String, channel: String, balance: Long, level: Int = 0) derives ReadWriter
final case class ReminderAction(id: String, key: String, message: String, email: String) derives ReadWriter
final case class ReminderLink(id: String, key: String, base: String) derives ReadWriter
final case class PaymentReply(status: String, promised: String, note: String) derives ReadWriter
final case class ReplyWindow(firm: String, invoice: String, balance: Long, currency: String, due: String, today: String) derives ReadWriter
final case class FollowUp(invoice: String, customerName: String, contact: APContact, currency: String, balance: Long, due: String,
  late: Int, status: String, promised: String, lastContact: String, credit: String, overduePromises: Int, disputes: Int, plan: ReminderPlan) derives ReadWriter
final case class PaymentPeriod(start: String, end: String, paid: Int, onTime: Int) derives ReadWriter
final case class CollectionsBoard(firm: String, currency: String, emailReady: Boolean, rows: List[FollowUp], total: Int, overdue: Int,
  missed: Int, disputes: Int, paid90: Int, late90: Int, contacted90: Int, replies90: Int, periods: List[PaymentPeriod]) derives ReadWriter
final case class ContactEvent(id: String, actor: String, channel: String, created: String, state: String, response: String,
  responded: String, promised: String, note: String, active: Boolean, level: Int) derives ReadWriter

final case class ReminderPlan(count: Int, level: Int, channel: String, pause: String, review: Boolean,
  reason: String, partial: Boolean, broken: Int) derives ReadWriter
final case class ReviewReminder(invoice: String, balance: Long, count: Int, reason: String) derives ReadWriter
final case class VoiceProfile(configured: Boolean, enrolled: Boolean) derives ReadWriter
final case class VoiceSample(consent: Boolean, pcm: String) derives ReadWriter
final case class VoicePreview(language: String, level: Int, invoice: String) derives ReadWriter
final case class VoiceAudio(wav: String, script: String) derives ReadWriter

// ---------- routes: which ways money can legally move ----------
/** Ask: payer country -> payee country, currency and amount, and who the counterparty and its bank are. */
final case class RouteQuery(fromCountry: String, toCountry: String, currency: String, amountCents: Long, direction: String = "pay",
                            counterpartyName: Option[String] = None, counterpartyBankId: Option[String] = None,
                            counterpartyRegion: Option[String] = None, purpose: Option[String] = None,
                            licenseRef: Option[String] = None) derives ReadWriter
final case class RegimeView(regime: String, name: String, appliesBecause: String, status: String, finding: String, source: String) derives ReadWriter
final case class ScreeningView(field: String, value: String, listedAs: String, regimes: List[String], applies: Boolean) derives ReadWriter
/** One rail. status: available | needs_review | needs_license | prohibited | unavailable */
final case class RouteView(rail: String, name: String, kind: String, status: String, settlement: String, cost: String,
                           reasons: List[String], processors: List[String]) derives ReadWriter
final case class RouteAnswer(verdict: String, summary: String, fromCountry: String, toCountry: String, currency: String, amountCents: Long,
                             regimes: List[RegimeView], screening: List[ScreeningView], routes: List[RouteView], recommended: Option[String],
                             requirements: List[String], notes: List[String], rulesAsOf: String, disclaimer: String) derives ReadWriter

// ---------- payment requests (collect) and settlement ----------
final case class PayInstruction(label: String, value: String) derives ReadWriter
/** One way to pay: UPI | VA | BANK_TRANSFER | SEPA | SWIFT | SRVA | CIPS | CARD | LOCAL_COLLECTION */
final case class PayModeView(mode: String, title: String, rails: List[String], status: String, settlement: String,
                             instructions: List[PayInstruction], link: Option[String], qrSvg: Option[String], processor: Option[String],
                             notes: List[String]) derives ReadWriter
/** status: compliance_review | open | partially_paid | paid | expired | cancelled | refunded
  * settlementStatus: none | pending (at the processor) | settled (processor paid out) | in_bank (seen on our bank statement) */
final case class PaymentRequestRow(requestId: String, invoiceId: String, customerId: String, customerName: String, currency: String,
                                   amountCents: Long, paidCents: Long, status: String, settlementStatus: String, verdict: String,
                                   modes: List[String], createdAt: String, createdBy: String, expiresAt: String, payPath: String) derives ReadWriter
final case class ProcessorPaymentRow(processor: String, paymentId: String, requestId: Option[String], invoiceId: Option[String], method: Option[String],
                                     currency: String, amountCents: Long, feeCents: Long, taxCents: Long, status: String,
                                     settlementId: Option[String], postingStatus: String, utr: Option[String], at: String, error: Option[String]) derives ReadWriter
/** A processor payout to our bank. status: processed (the processor says so) | in_bank (our statement shows it) */
final case class SettlementRow(processor: String, settlementId: String, currency: String, netCents: Long, feeCents: Long, taxCents: Long,
                               utr: Option[String], status: String, payments: Int, unallocated: Boolean, source: String, at: String,
                               bankRef: Option[String]) derives ReadWriter
final case class PaymentRequestDetail(row: PaymentRequestRow, reference: String, summary: String, modes: List[PayModeView],
                                      withheld: List[PayInstruction], route: Option[RouteAnswer], payments: List[ProcessorPaymentRow],
                                      settlements: List[SettlementRow], timeline: List[AuditRow]) derives ReadWriter
final case class ProcessorView(id: String, name: String, connected: Boolean, channelId: Option[String], webhookPath: Option[String],
                               merchantCountries: List[String], methods: List[String], settlement: String) derives ReadWriter
final case class CollectOverview(requests: List[PaymentRequestRow], statuses: List[StatusCount], settlements: List[SettlementRow],
                                 payments: List[ProcessorPaymentRow], processors: List[ProcessorView]) derives ReadWriter
final case class NewPaymentRequest(invoiceId: String, by: String, modes: List[String] = Nil, expiresInDays: Option[Int] = None,
                                   purpose: Option[String] = None, licenseRef: Option[String] = None) derives ReadWriter
final case class CreatedRequest(requestId: String, status: String, verdict: String, summary: String, payPath: String, modes: List[String]) derives ReadWriter
final case class RequestAction(by: String, note: Option[String] = None) derives ReadWriter
/** Compliance signs off a counterparty whose route needs review or a license. subject: vendor:<id> */
final case class RouteClearance(subject: String, by: String, note: String, days: Int = 90) derives ReadWriter
/** Demo only: what a processor would send. kind: captured | failed | refunded | settled | bank_credit */
final case class SimulateProcessor(processor: String, kind: String) derives ReadWriter
/** A payment that came in some other way (cheque, cash, a transfer we already see, netting): settle the invoice with it. */
final case class ManualSettlement(invoiceId: String, amountCents: Long, method: String, reference: String, by: String) derives ReadWriter
/** The public page a customer opens: no internal detail beyond what they need to pay. */
final case class PublicPayPage(payee: String, invoiceId: String, requestId: String, reference: String, currency: String, amountCents: Long,
                               dueCents: Long, status: String, expiresAt: String, modes: List[PayModeView]) derives ReadWriter

object CollectRules:
  val modes = List("UPI", "VA", "BANK_TRANSFER", "SEPA", "SWIFT", "SRVA", "CIPS", "CARD", "LOCAL_COLLECTION")
  val manualMethods = List("cheque", "cash", "bank_transfer", "demand_draft", "netting", "other")
  val routeStatusLabels: Map[String, String] = Map("available" -> "Available", "needs_review" -> "Needs compliance review",
    "needs_license" -> "Only under a license", "prohibited" -> "Prohibited", "unavailable" -> "Not possible", "clear" -> "Clear")
  def checkNew(r: NewPaymentRequest): List[String] =
    List(
      Option.when(r.invoiceId.trim.isEmpty)("Pick an invoice."),
      Option.when(r.by.trim.length < 2)("Say who is sending the request."),
      r.expiresInDays.filter(d => d < 1 || d > 90).map(_ => "A request can stay open 1 to 90 days."),
      Option.when(r.modes.exists(m => !modes.contains(m)))(s"Modes are ${modes.mkString(", ")}.")).flatten
  def checkManual(m: ManualSettlement): List[String] =
    List(
      Option.when(m.amountCents <= 0)("The amount must be more than zero."),
      Option.when(!manualMethods.contains(m.method))(s"Method is one of ${manualMethods.mkString(", ")}."),
      Option.when(m.reference.trim.length < 3)("Give the cheque number, receipt number or bank reference."),
      Option.when(m.by.trim.length < 2)("Say who is recording it.")).flatten
  def checkRoute(q: RouteQuery): List[String] =
    List(
      Option.when(!q.fromCountry.trim.matches("[A-Za-z]{2}"))("From: a two-letter country code (US, IN, RU ...)."),
      Option.when(!q.toCountry.trim.matches("[A-Za-z]{2}"))("To: a two-letter country code."),
      Option.when(!q.currency.trim.matches("[A-Za-z]{3}"))("Currency: a three-letter code (USD, INR, EUR ...)."),
      Option.when(q.amountCents <= 0)("The amount must be more than zero.")).flatten
