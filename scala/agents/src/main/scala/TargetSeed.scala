package i2c.agents

import java.nio.file.{Files, Path}
import java.nio.file.attribute.PosixFilePermissions
import java.time.LocalDate

/** Demo data for the target-architecture features: three simulated practice firms (a CA firm, a CS firm and a law
  * firm) with clients, bills, a bank statement and a Form 26AS file, the ground truth for their receipts, and demo
  * people for every role with generated passwords (written to DATA_DIR/credentials/demo-users.txt, never printed in
  * full and never committed). No real data. */
object TargetSeed:
  final case class Firm(id: String, name: String, city: String, kind: String)
  val firms = List(Firm("sharma-ca", "Sharma & Associates, Chartered Accountants", "Mumbai", "ca"),
    Firm("iyer-cs", "Iyer Corporate Secretarial LLP", "Chennai", "cs"),
    Firm("mehta-law", "Mehta Legal Chambers", "New Delhi", "law"))

  private val clientNames = Map(
    "ca" -> List("Kaveri Textiles Pvt Ltd", "Nandi Agro Foods LLP", "Ranjan Steel Traders", "Sahyadri Hospitals Pvt Ltd", "Orbit Softlabs Pvt Ltd", "Dr Meera Kulkarni"),
    "cs" -> List("Tamarind Fintech Pvt Ltd", "Coromandel Logistics Ltd", "Vellore Pharma Pvt Ltd", "Bluewater Resorts Pvt Ltd", "Anand Ventures LLP"),
    "law" -> List("Indus Realty Developers Pvt Ltd", "Yamuna Power Projects Ltd", "Saffron Retail Pvt Ltd", "Gulmohar Housing Society", "Northstar Media Pvt Ltd"))
  private val serviceFor = Map("ca" -> List("audit", "tax_return", "gst_filing", "advisory"), "cs" -> List("roc_filing", "retainer", "advisory"),
    "law" -> List("legal_opinion", "litigation", "retainer"))

  private def tan(i: Int, firm: Int) = f"MUM${"KNRSOTCVBAIYSGN".charAt((i + firm * 5) % 15)}$i%02d${firm}%03d${"ABCDEFGHJK".charAt(i % 10)}".take(10)
  private def pan(i: Int, firm: Int) = f"AA${"CFPHT".charAt(i % 5)}${"KLMNP".charAt(firm % 5)}${"QRSTU".charAt(i % 5)}${1000 + i * 37 + firm}%04d${"ABCDEFGHJK".charAt(i % 10)}"

  def run(reset: Boolean): Unit =
    Platform.migrate()
    val data = Path.of(Config.dataDir)
    Db.use { db =>
      if reset then
        Db.exec(db, "TRUNCATE practice_tds_credits, practice_promises, practice_reminders, practice_allocations, practice_receipts, practice_bills, practice_clients, " +
          "extraction_tasks, pending_remittances, invoice_checks, credit_actions, forecasts, refund_requests, on_account, memory_facts, change_requests, tenant_policy, " +
          "event_deliveries, webhook_subscriptions, domain_events, model_calls, app_sessions, app_users CASCADE")
      // practice firms are tenants with product = practice
      for f <- firms do
        Db.exec(db, "INSERT INTO tenants(tenant_id, name, country, base_currency, city, product) VALUES (?,?,?,?,?,'practice') ON CONFLICT (tenant_id) DO UPDATE SET product='practice'",
          f.id, f.name, "IN", "INR", f.city)
    }
    val today = LocalDate.now()
    val truth = ujson.Arr()
    for (f, fi) <- firms.zipWithIndex do
      if Practice.clients(f.id).isEmpty then
        val cs = clientNames(f.kind).zipWithIndex.map { (n, i) =>
          Practice.addClient(f.id, n, Some(pan(i, fi)), None, Some(s"accounts${i + 1}@client${fi}.example"), Some(f"+91 98${fi}%01d00 ${10000 + i}%05d"),
            deductsTds = !n.startsWith("Dr ") && !n.contains("Society"), "system:seed")
        }
        // six months of bills: one or two per client per month, 30-day terms
        val rnd = scala.util.Random(42 + fi)
        for (c, ci) <- cs.zipWithIndex; m <- 6 to 1 by -1 if rnd.nextDouble() < 0.8 do
          val fee = (rnd.nextInt(40) + 5) * 500000L // ₹25,000 to ₹2,20,000
          Practice.raiseBill(f.id, c.id, serviceFor(f.kind)(rnd.nextInt(serviceFor(f.kind).size)), fee, today.minusMonths(m).withDayOfMonth(1 + ci * 3), 30, "system:seed")
        // a bank statement: most older bills paid, with TDS where the client deducts it; some puzzles
        val bills = Practice.bills(f.id).filter(_.dueDate.isBefore(today.minusDays(5)))
        val lines = List.newBuilder[String]
        var n = 0
        def credit(date: LocalDate, narration: String, ref: String, amount: Long) =
          lines += s"${date.format(java.time.format.DateTimeFormatter.ofPattern("dd/MM/yy"))},$narration,$ref,${date.format(java.time.format.DateTimeFormatter.ofPattern("dd/MM/yy"))},,\"${BigDecimal(amount) / 100}\",\"0.00\""
        for (b, bi) <- bills.zipWithIndex if bi % 4 != 3 do
          val c = cs.find(_.id == b.client).get
          n += 1
          val ref = f"UTR${fi}%01d${n}%08d"
          val date = b.dueDate.plusDays(bi % 9)
          val amount = b.total - b.tdsExpected
          val payer = c.name.toUpperCase.replace(" PVT LTD", " PRIVATE LIMITED")
          val narration = if bi % 5 == 0 then s"NEFT-$ref-$payer-${b.id}" else s"NEFT-$ref-$payer"
          credit(date, narration, ref, amount)
          truth.arr += ujson.Obj("tenant" -> f.id, "bank_ref" -> ref, "client_id" -> c.id, "bills" -> ujson.Arr(b.id), "cash_paise" -> amount, "tds_paise" -> b.tdsExpected)
        // an unknown payer and an advance from a client with nothing open
        n += 1; credit(today.minusDays(3), s"IMPS-UTR${fi}9999${n}-RAHUL TRADING CO", s"UTR${fi}9999$n", 1180000L)
        truth.arr += ujson.Obj("tenant" -> f.id, "bank_ref" -> s"UTR${fi}9999$n", "client_id" -> ujson.Null, "bills" -> ujson.Arr(), "cash_paise" -> 0, "tds_paise" -> 0)
        val csv = (List(f.name.toUpperCase, "Account No : 50100" + fi + "000123456", "", "Date,Narration,Chq./Ref.No.,Value Dt,Withdrawal Amt.,Deposit Amt.,Closing Balance") ++ lines.result()).mkString("\n") + "\n"
        val dir = data.resolve("practice").resolve(f.id)
        Files.createDirectories(dir)
        Files.writeString(dir.resolve("hdfc-statement.csv"), csv)
        // Form 26AS: TDS the clients reported; one client under-reports, one has not filed its last quarter
        val tdsRows = truth.arr.filter(t => t("tenant").str == f.id && t("tds_paise").num > 0).zipWithIndex.flatMap { (t, i) =>
          val c = cs.find(_.id == t("client_id").str).get
          val ci = cs.indexOf(c)
          val b = Practice.bills(f.id).find(_.id == t("bills")(0).str).get
          val reported = if ci == 1 then t("tds_paise").num.toLong / 2 else t("tds_paise").num.toLong
          if ci == 2 && i % 2 == 0 then None
          else Some(s"${tan(ci, fi)},${c.name},194J,${b.dueDate},${BigDecimal(b.fee) / 100},${BigDecimal(reported) / 100}")
        }
        Files.writeString(dir.resolve("form26as.csv"), ("deductor_tan,deductor_name,section,transaction_date,amount_paid,tds_deposited" :: tdsRows.toList).mkString("\n") + "\n")
    Files.writeString(data.resolve("gold_practice.json"), ujson.write(ujson.Obj("receipts" -> truth), indent = 2))
    seedUsers(data)
    println(s"practice edition: ${firms.size} firms (${firms.map(_.id).mkString(", ")}); statements and Form 26AS in ${data.resolve("practice")}")

  /** One person per role in each demo company, with generated passwords. */
  def seedUsers(data: Path): Unit =
    if Users.list(None).nonEmpty then return
    val out = List.newBuilder[String]
    def make(id: String, name: String, role: String, tenants: Set[String]) =
      val pw = Platform.randomToken(12) + "Aa1"
      Users.create(id, name, role, tenants, pw, "system:seed")
      out += f"$id%-22s $role%-20s ${tenants.mkString(",")}%-22s $pw"
    val enterprise = Set("acme-us", "acme-in")
    for (id, name, role) <- List(("cash.analyst", "Asha Cash Analyst", "cash_analyst"), ("deductions.analyst", "Dev Deductions", "deductions_analyst"),
        ("collector", "Kiran Collector", "collector"), ("credit.manager", "Ravi Credit", "credit_manager"), ("billing", "Neha Billing", "billing_specialist"),
        ("ar.manager", "Meera AR Manager", "ar_manager"), ("controller", "Arjun Controller", "controller"), ("ai.engineer", "Sam AI Engineer", "ai_engineer"),
        ("platform.admin", "Pat Platform Admin", "platform_admin"), ("owner", "Olive Owner", "owner")) do make(id, name, role, enterprise)
    for f <- firms do
      make(s"${f.id}.partner", s"Partner, ${f.name.takeWhile(_ != ',')}", "partner", Set(f.id))
      make(s"${f.id}.exec", s"Accounts, ${f.name.takeWhile(_ != ',')}", "accounts_executive", Set(f.id))
    val dir = data.resolve("credentials")
    Files.createDirectories(dir)
    val file = dir.resolve("demo-users.txt")
    Files.writeString(file, ("# demo sign-ins (generated; local only)\n" :: out.result()).mkString("\n") + "\n")
    scala.util.Try(Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------")))
    println(s"demo people: ${out.result().size} sign-ins, passwords in $file")

  /** Import each firm's statement and Form 26AS, then compare what was recorded automatically with the ground truth. */
  def evaluate(): Boolean =
    val data = Path.of(Config.dataDir)
    val gold = ujson.read(Files.readString(data.resolve("gold_practice.json")))("receipts").arr.toList
    var wrong = 0; var recorded = 0
    for f <- firms do
      val dir = data.resolve("practice").resolve(f.id)
      Practice.importStatement(f.id, "hdfc-statement.csv", Files.readString(dir.resolve("hdfc-statement.csv")), "system:evaluation")
      Practice.import26AS(f.id, "form26as.csv", Files.readString(dir.resolve("form26as.csv")), "system:evaluation")
      val got = Db.use(db => Db.rows(db,
        """SELECT r.bank_ref, r.client_id, coalesce(string_agg(a.bill_id, ',' ORDER BY a.bill_id), ''), coalesce(sum(a.cash_paise),0), coalesce(sum(a.tds_paise),0)
           FROM practice_receipts r LEFT JOIN practice_allocations a USING (receipt_id) WHERE r.tenant_id=? AND r.status='recorded' GROUP BY 1,2""", f.id)(r =>
        r.getString(1) -> (r.getString(2), r.getString(3), r.getLong(4), r.getLong(5))).toMap)
      for (ref, (client, bills, cash, tds)) <- got do
        recorded += 1
        gold.find(g => g("tenant").str == f.id && g("bank_ref").str == ref) match
          case Some(g) if g("client_id").strOpt.contains(client) && g("bills").arr.map(_.str).mkString(",") == bills && g("cash_paise").num.toLong == cash && g("tds_paise").num.toLong == tds => ()
          case other => wrong += 1; println(s"  WRONG ${f.id} $ref: recorded $client $bills $cash+$tds, truth ${other.map(_.render()).getOrElse("none")}")
      val total = gold.count(_("tenant").str == f.id)
      val short = Practice.tdsReconciliation(f.id).filter(_("shortfallPaise").num > 0)
      println(f"  ${f.id}%-10s ${got.size}%3d of $total%3d receipts recorded automatically; TDS shortfall listed for ${short.size} client-quarter(s)")
    println(s"PRACTICE: $recorded recorded automatically, $wrong wrong -> ${if wrong == 0 then "PASS" else "FAIL"}")
    wrong == 0
