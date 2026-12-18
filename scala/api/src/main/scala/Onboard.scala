package i2c.server

import i2c.agents.Db
import i2c.api.*
import java.sql.Connection

/** Onboarding a new company: tenant, bank accounts, then customers, open invoices, vendors and open bills from CSV.
  *
  * This is admin setup of master data and opening balances, written directly in one transaction per step. It never
  * touches a balance that already exists: re-importing a customer or vendor updates its details, while an invoice or bill
  * id that is already there is refused. Every row is checked with the same rules (`i2c.api.Import`) that the browser uses
  * for its preview. Imported vendors count as bank-verified, since they come from the books the company already pays from;
  * vendors added or changed later go through call-back verification as before. */
object Onboard:
  import Api.HttpError

  private def rows[T](sql: String, params: Any*)(f: java.sql.ResultSet => T): List[T] = Db.use(c => Db.rows(c, sql, params*)(f))
  private def fail(errors: List[RowError]): Nothing =
    throw HttpError(400, "invalid", errors.map(e => s"${e.field}: ${e.message}").mkString("; "))
  private def nz(s: Option[String]) = s.map(_.trim).filter(_.nonEmpty)

  def createTenant(t0: NewTenant): Tenant =
    val t = t0.copy(id = t0.id.trim, name = t0.name.trim, country = t0.country.trim.toUpperCase, baseCurrency = t0.baseCurrency.trim.toUpperCase,
      gstin = nz(t0.gstin).map(_.toUpperCase), pan = nz(t0.pan).map(_.toUpperCase), stateCode = nz(t0.stateCode).orElse(nz(t0.gstin).map(_.take(2))),
      upiVpa = nz(t0.upiVpa))
    val errors = Import.checkTenant(t)
    if errors.nonEmpty then fail(errors)
    if Api.tenants().exists(_.id == t.id) then throw HttpError(409, "exists", s"tenant ${t.id} already exists")
    Db.use(c => Db.exec(c, """INSERT INTO tenants(tenant_id, name, country, base_currency, gstin, pan, address_line1, city, pin, state_code, upi_vpa, invoice_terms)
                              VALUES (?,?,?,?,?,?,?,?,?,?,?,?)""",
      t.id, t.name, t.country, t.baseCurrency, t.gstin.orNull, t.pan.orNull, t.addressLine1.trim, t.city.trim, t.pin.trim, t.stateCode.orNull,
      t.upiVpa.orNull, t.invoiceTerms.trim))
    Api.tenant(t.id)

  def addBankAccount(t: String, b0: NewBankAccount): OnboardingStatus =
    val b = b0.copy(accountId = b0.accountId.trim.toLowerCase, bankName = b0.bankName.trim, accountNo = b0.accountNo.replace(" ", "").toUpperCase,
      bankId = b0.bankId.trim.toUpperCase, currency = b0.currency.trim.toUpperCase)
    val errors = Import.checkBank(b)
    if errors.nonEmpty then fail(errors)
    Db.use { c =>
      c.setAutoCommit(false)
      if rows("SELECT 1 FROM tenant_bank_accounts WHERE tenant_id=? AND account_id=?", t, b.accountId)(_.getInt(1)).nonEmpty then
        throw HttpError(409, "exists", s"account ${b.accountId} already exists")
      if b.defaultForPayments then
        Db.exec(c, "UPDATE tenant_bank_accounts SET is_default_for_payments=false WHERE tenant_id=? AND currency=?", t, b.currency)
      // Indian bank accounts pay by the bank's bulk CSV unless the bank takes pain.001 (most H2H and API links do)
      val format = if b.channel == "upload" && Validate.ifsc(b.bankId) then "bank_csv" else "pain.001"
      Db.exec(c, """INSERT INTO tenant_bank_accounts(tenant_id, account_id, bank_name, account_no, bank_id, currency, channel, payment_format, is_default_for_payments)
                    VALUES (?,?,?,?,?,?,?,?,?)""", t, b.accountId, b.bankName, b.accountNo, b.bankId, b.currency, b.channel, format, b.defaultForPayments)
      c.commit()
    }
    status(t)

  def known(t: String, kind: String): List[String] = kind match
    case "customers" => rows("SELECT customer_id FROM customers WHERE tenant_id=? ORDER BY 1", t)(_.getString(1))
    case "vendors" => rows("SELECT vendor_id FROM vendors WHERE tenant_id=? ORDER BY 1", t)(_.getString(1))
    case other => throw HttpError(404, "unknown_kind", s"$other (customers or vendors)")

  def status(t: String): OnboardingStatus =
    val tenant = Api.tenant(t)
    def n(sql: String) = rows(sql, t)(_.getInt(1)).head
    val banks = n("SELECT count(*) FROM tenant_bank_accounts WHERE tenant_id=?")
    val customers = n("SELECT count(*) FROM customers WHERE tenant_id=?")
    val invoices = n("SELECT count(*) FROM invoices WHERE tenant_id=?")
    val vendors = n("SELECT count(*) FROM vendors WHERE tenant_id=?")
    val bills = n("SELECT count(*) FROM bills WHERE tenant_id=?")
    val scored = n("SELECT count(*) FROM risk_scores WHERE tenant_id=?")
    def step(name: String, done: Boolean) = StatusCount(name, if done then 1 else 0)
    OnboardingStatus(tenant, banks, customers, invoices, vendors, bills, scored,
      List(step("company", true), step("bank", banks > 0), step("customers", customers > 0), step("invoices", invoices > 0),
        step("vendors", vendors > 0), step("bills", bills > 0), step("score", scored > 0)))

  def importCsv(t: String, req: ImportRequest): ImportResult =
    val tenant = Api.tenant(t)
    if req.csv.length > 20 * 1024 * 1024 then throw HttpError(413, "too_large", "CSV files over 20 MB: split them into parts")
    val knownIds = req.kind match
      case "invoices" => known(t, "customers").toSet
      case "bills" => known(t, "vendors").toSet
      case _ => Set.empty[String]
    if req.kind == "invoices" && knownIds.isEmpty then return ImportResult(req.kind, 0, List(RowError(0, "customer_id", "import customers first")), "nothing imported")
    if req.kind == "bills" && knownIds.isEmpty then return ImportResult(req.kind, 0, List(RowError(0, "vendor_id", "import vendors first")), "nothing imported")
    val (recs, errors) = Import.check(req.kind, req.csv, tenant.baseCurrency, knownIds)
    if errors.nonEmpty then return ImportResult(req.kind, 0, errors.take(200), s"${errors.size} problem(s); nothing imported")
    val (table, idCol) = req.kind match
      case "customers" => ("customers", "customer_id")
      case "invoices" => ("invoices", "invoice_id")
      case "vendors" => ("vendors", "vendor_id")
      case _ => ("bills", "bill_id")
    val ids = recs.map(_(idCol).trim)
    // ids are global keys: one tenant can't take another's, and invoices and bills are never imported twice
    val clash: List[(String, String)] = Db.use { c =>
      val ps = c.prepareStatement(s"SELECT $idCol, tenant_id FROM $table WHERE $idCol = ANY(?)")
      ps.setArray(1, c.createArrayOf("text", ids.toArray[AnyRef]))
      val rs = ps.executeQuery()
      val out = List.newBuilder[(String, String)]
      while rs.next() do out += ((rs.getString(1), rs.getString(2)))
      out.result()
    }
    val lineOf = ids.zipWithIndex.toMap.view.mapValues(_ + 2).toMap
    val clashErrors = clash.collect {
      case (id, other) if other != t => RowError(lineOf(id), idCol, s"$id is already used by another company: use your own prefix")
      case (id, _) if req.kind == "invoices" || req.kind == "bills" => RowError(lineOf(id), idCol, s"$id was already imported")
    }
    if clashErrors.nonEmpty then return ImportResult(req.kind, 0, clashErrors.sortBy(_.line).take(200), s"${clashErrors.size} problem(s); nothing imported")
    Db.use { c =>
      c.setAutoCommit(false)
      req.kind match
        case "customers" => customers(c, tenant, recs)
        case "invoices" => invoices(c, tenant, recs)
        case "vendors" => vendors(c, tenant, recs)
        case _ => bills(c, tenant, recs)
      c.commit()
    }
    ImportResult(req.kind, recs.size, Nil, s"${recs.size} ${req.kind} imported")

  private def v(r: Map[String, String], k: String): Option[String] = r.get(k).map(_.trim).filter(_.nonEmpty)
  private def cents(r: Map[String, String], k: String): Option[Long] = v(r, k).flatMap(Import.money)
  /** Taxable value when the file leaves it out: Indian invoices at the common 18% GST, otherwise the full amount. */
  private def taxableOf(amount: Long, ccy: String) = if ccy == "INR" then amount * 100 / 118 else amount

  private def customers(c: Connection, t: Tenant, recs: List[Map[String, String]]): Unit =
    val ps = c.prepareStatement("""INSERT INTO customers(customer_id, tenant_id, name, gstin, city, pin, state_code, country, tds_rates_bps, credit_limit_cents, segment, email, onboarded_on)
      VALUES (?,?,?,?,?,?,?,?,?,?,?,?,current_date)
      ON CONFLICT (customer_id) DO UPDATE SET name=EXCLUDED.name, gstin=EXCLUDED.gstin, city=EXCLUDED.city, pin=EXCLUDED.pin, state_code=EXCLUDED.state_code,
        tds_rates_bps=EXCLUDED.tds_rates_bps, credit_limit_cents=EXCLUDED.credit_limit_cents, segment=EXCLUDED.segment, email=EXCLUDED.email
      WHERE customers.tenant_id = EXCLUDED.tenant_id""")
    val payer = c.prepareStatement("INSERT INTO payer_ids(tenant_id, kind, value, customer_id) VALUES (?,?,?,?) ON CONFLICT (tenant_id, kind, value) DO UPDATE SET customer_id=EXCLUDED.customer_id")
    for r <- recs do
      val id = r("customer_id").trim
      val gstin = v(r, "gstin").map(_.toUpperCase)
      ps.setString(1, id); ps.setString(2, t.id); ps.setString(3, r("name").trim); ps.setString(4, gstin.orNull)
      ps.setString(5, v(r, "city").getOrElse("")); ps.setString(6, v(r, "pin").getOrElse(""))
      ps.setString(7, v(r, "state_code").orElse(gstin.map(_.take(2))).orNull); ps.setString(8, t.country)
      ps.setArray(9, c.createArrayOf("integer", v(r, "tds_rates_bps").map(_.split(';').map(x => Int.box(x.toInt))).getOrElse(Array.empty[Integer]).asInstanceOf[Array[AnyRef]]))
      cents(r, "credit_limit").filter(_ > 0) match { case Some(l) => ps.setLong(10, l); case None => ps.setNull(10, java.sql.Types.BIGINT) }
      ps.setString(11, v(r, "segment").map(_.toLowerCase).orNull); ps.setString(12, v(r, "email").orNull)
      ps.addBatch()
      def pid(kind: String, value: String) = { payer.setString(1, t.id); payer.setString(2, kind); payer.setString(3, value); payer.setString(4, id); payer.addBatch() }
      pid("name", r("name").trim.toUpperCase)
      v(r, "virtual_account").foreach(x => pid("virtual_account", x.toUpperCase))
      v(r, "vpa").foreach(x => pid("vpa", x.toLowerCase))
    ps.executeBatch(); payer.executeBatch()

  private def invoices(c: Connection, t: Tenant, recs: List[Map[String, String]]): Unit =
    val ps = c.prepareStatement("""INSERT INTO invoices(invoice_id, tenant_id, customer_id, currency, amount_cents, taxable_cents, open_cents, invoice_date, due_date, paid_at)
      VALUES (?,?,?,?,?,?,?,?::date,?::date,?::date)""")
    for r <- recs do
      val ccy = v(r, "currency").map(_.toUpperCase).getOrElse(t.baseCurrency)
      val amount = cents(r, "amount").get
      val open = cents(r, "open_amount").getOrElse(amount)
      val due = Import.date(r("due_date")).get
      ps.setString(1, r("invoice_id").trim); ps.setString(2, t.id); ps.setString(3, r("customer_id").trim); ps.setString(4, ccy)
      ps.setLong(5, amount); ps.setLong(6, cents(r, "taxable").getOrElse(taxableOf(amount, ccy))); ps.setLong(7, open)
      ps.setString(8, Import.date(r("invoice_date")).get); ps.setString(9, due)
      ps.setString(10, if open == 0 then due else null) // paid history without a payment date: assume on the due date
      ps.addBatch()
    ps.executeBatch()

  private def vendors(c: Connection, t: Tenant, recs: List[Map[String, String]]): Unit =
    val ps = c.prepareStatement("""INSERT INTO vendors(vendor_id, tenant_id, name, country, currency, pan, gstin, account_no, bank_id, vpa, tds_section, tds_rate_bps, bank_verified, email)
      VALUES (?,?,?,?,?,?,?,?,?,?,?,?,true,?)
      ON CONFLICT (vendor_id) DO UPDATE SET name=EXCLUDED.name, pan=EXCLUDED.pan, gstin=EXCLUDED.gstin, tds_section=EXCLUDED.tds_section,
        tds_rate_bps=EXCLUDED.tds_rate_bps, email=EXCLUDED.email,
        -- changed bank details are never trusted until a call-back confirms them
        bank_verified = vendors.bank_verified AND vendors.account_no IS NOT DISTINCT FROM EXCLUDED.account_no AND vendors.bank_id IS NOT DISTINCT FROM EXCLUDED.bank_id
                        AND vendors.vpa IS NOT DISTINCT FROM EXCLUDED.vpa,
        account_no=EXCLUDED.account_no, bank_id=EXCLUDED.bank_id, vpa=EXCLUDED.vpa
      WHERE vendors.tenant_id = EXCLUDED.tenant_id""")
    for r <- recs do
      ps.setString(1, r("vendor_id").trim); ps.setString(2, t.id); ps.setString(3, r("name").trim); ps.setString(4, t.country)
      ps.setString(5, v(r, "currency").map(_.toUpperCase).getOrElse(t.baseCurrency)); ps.setString(6, v(r, "pan").map(_.toUpperCase).orNull)
      ps.setString(7, v(r, "gstin").map(_.toUpperCase).orNull); ps.setString(8, v(r, "account_no").map(_.replace(" ", "").toUpperCase).orNull)
      ps.setString(9, v(r, "ifsc_or_bic").map(_.toUpperCase).orNull); ps.setString(10, v(r, "vpa").map(_.toLowerCase).orNull)
      ps.setString(11, v(r, "tds_section").map(_.toUpperCase).orNull); ps.setInt(12, v(r, "tds_rate_bps").map(_.toInt).getOrElse(0))
      ps.setString(13, v(r, "email").orNull)
      ps.addBatch()
    ps.executeBatch()

  private def bills(c: Connection, t: Tenant, recs: List[Map[String, String]]): Unit =
    val ps = c.prepareStatement("""INSERT INTO bills(bill_id, tenant_id, vendor_id, vendor_bill_no, bill_date, due_date, currency, gross_cents, taxable_cents, open_cents)
      VALUES (?,?,?,?,?::date,?::date,?,?,?,?)""")
    for r <- recs do
      val ccy = v(r, "currency").map(_.toUpperCase).getOrElse(t.baseCurrency)
      val gross = cents(r, "gross").get
      ps.setString(1, r("bill_id").trim); ps.setString(2, t.id); ps.setString(3, r("vendor_id").trim); ps.setString(4, r("vendor_bill_no").trim)
      ps.setString(5, Import.date(r("bill_date")).get); ps.setString(6, Import.date(r("due_date")).get); ps.setString(7, ccy)
      ps.setLong(8, gross); ps.setLong(9, cents(r, "taxable").getOrElse(taxableOf(gross, ccy))); ps.setLong(10, gross)
      ps.addBatch()
    ps.executeBatch()
