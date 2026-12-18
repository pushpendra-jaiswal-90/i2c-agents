package i2c.agents

import i2c.api.Validate
import java.nio.file.{Files, Path}
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import org.postgresql.copy.CopyManager
import org.postgresql.core.BaseConnection
import scala.collection.mutable

/** A large synthetic tenant for load and model testing: thousands of customers with two years of orders, invoices and
  * payments, each customer given a behaviour (steady, growing, slow payer, deteriorating, churning) that the churn and
  * credit scores should pick up; pending orders for next-order decisions; today's receipts as bank files in four formats
  * with a gold set; and vendors with bills for AP runs.
  *
  * Only the named tenant is replaced. Deterministic for a given seed. Bulk-loaded with COPY. */
object Synth:
  final case class Opts(tenant: String = "synth-in", customers: Int = 2000, months: Int = 24, seed: Long = 42,
                        asOf: LocalDate = LocalDate.now(), receipts: Int = 1500, vendors: Int = 200)

  private val firsts = Vector("Shree", "Sai", "Om", "Balaji", "Ganesh", "Lakshmi", "Krishna", "Durga", "Mahalaxmi", "Jai", "Sri Venkateswara",
    "New", "Royal", "Star", "Metro", "City", "Golden", "Classic", "Prime", "Apna", "Hindustan", "Bharat", "National", "Sunrise", "Evergreen")
  private val seconds = Vector("Traders", "Distributors", "Enterprises", "Agencies", "Retail", "Marketing", "Stores", "Supermart", "Wholesale",
    "Sales Corporation", "Mart", "Foods", "Provisions", "General Stores", "Commerce")
  private val suffixes = Vector("Pvt Ltd", "LLP", "", "", "& Co", "Pvt Ltd")
  private val cities = Vector(("Mumbai", "27"), ("Pune", "27"), ("Nagpur", "27"), ("Bengaluru", "29"), ("Mysuru", "29"), ("New Delhi", "07"),
    ("Chennai", "33"), ("Coimbatore", "33"), ("Hyderabad", "36"), ("Kolkata", "19"), ("Ahmedabad", "24"), ("Surat", "24"), ("Jaipur", "08"),
    ("Lucknow", "09"), ("Indore", "23"), ("Kochi", "32"), ("Patna", "10"), ("Bhubaneswar", "21"), ("Guwahati", "18"), ("Chandigarh", "04"))
  private val segments = Vector("distributor", "distributor", "distributor", "modern_trade", "general_trade", "quick_commerce", "horeca")
  private val banks = Vector("HDFC", "ICIC", "SBIN", "UTIB", "KKBK", "PUNB", "BARB", "CNRB", "YESB", "IDIB")

  final case class Cust(id: String, name: String, city: String, state: String, segment: String, archetype: String, gstin: String,
                        baseMonthly: Long, gapDays: Int, termsDays: Int, tdsBps: Int, va: String)
  final case class Inv(id: String, cust: String, date: LocalDate, due: LocalDate, amount: Long, taxable: Long, open: Long, paidAt: Option[LocalDate], order: String)

  private def pan(rng: scala.util.Random, kind: Char): String =
    val l = () => ('A' + rng.nextInt(26)).toChar
    s"${l()}${l()}${l()}$kind${l()}${f"${rng.nextInt(10000)}%04d"}${l()}"
  def gstin(rng: scala.util.Random, state: String): String =
    val first14 = s"$state${pan(rng, 'C')}1Z"
    first14 + Validate.gstinCheckChar(first14)

  /** Prefix for this tenant's customer, invoice, order, vendor and bill ids, which are unique across tenants.
    * The first 6 letters of the tenant id (synth-in -> SYNTHI), unless another tenant already uses them
    * (synth-ui and synth-ui2): then 4 letters and a 2-character tag derived from the tenant id. */
  def idCode(t: String): String =
    val base = t.toUpperCase.replaceAll("[^A-Z0-9]", "").take(6)
    def takenByOther(c: String) = Db.use(db => Db.rows(db, "SELECT 1 FROM customers WHERE customer_id LIKE ? AND tenant_id <> ? LIMIT 1", c + "-%", t)(_.getInt(1))).nonEmpty
    if !takenByOther(base) then base
    else
      val h = Math.floorMod(t.hashCode, 1296)
      Iterator.from(0).map(i => base.take(4) + Integer.toString((h + i * 37) % 1296 + 1296, 36).toUpperCase.takeRight(2)).find(!takenByOther(_)).get

  def run(o: Opts): Unit =
    Schema.migrate()
    val rng = scala.util.Random(o.seed)
    val start = o.asOf.minusMonths(o.months.toLong).withDayOfMonth(1)
    val t = o.tenant
    val code = idCode(t)
    println(s"synthetic tenant $t: ${o.customers} customers, ${o.months} months to ${o.asOf}, seed ${o.seed}")

    // ---------- customers ----------
    val arch = Vector.fill(55)("steady") ++ Vector.fill(12)("growing") ++ Vector.fill(15)("slow_payer") ++ Vector.fill(8)("deteriorating") ++ Vector.fill(10)("churning")
    val usedNames = mutable.Set.empty[String]
    val customers = (1 to o.customers).map { k =>
      val (city, st) = cities(rng.nextInt(cities.size))
      val raw = s"${firsts(rng.nextInt(firsts.size))} ${seconds(rng.nextInt(seconds.size))} ${suffixes(rng.nextInt(suffixes.size))}".trim
      // names are unique per tenant (the bank narration's remitter name resolves the payer when nothing else does)
      val name = Iterator(raw, s"$raw $city").concat(Iterator.from(2).map(n => s"$raw $city $n")).find(x => !usedNames(x.toUpperCase)).get
      usedNames += name.toUpperCase
      // monthly business from ₹2 lakh to about ₹1.5 crore (log-normal)
      val base = (math.exp(math.log(2_00_000.0) + rng.nextGaussian().abs * 1.6) * 100).toLong.min(1_50_00_000_00L)
      Cust(f"$code-C$k%05d", name, city, st, segments(rng.nextInt(segments.size)), arch(rng.nextInt(arch.size)), gstin(rng, st),
        base, 7 + rng.nextInt(24), Vector(30, 30, 45, 60)(rng.nextInt(4)), if rng.nextDouble() < 0.6 then 10 else 0, f"${code}VA$k%06d")
    }.toVector

    // ---------- orders -> invoices -> payments ----------
    val invoices = mutable.ArrayBuffer.empty[Inv]
    val deductions = mutable.ArrayBuffer.empty[(String, String, Long, String, LocalDate, String)] // invoice, payment ref, amount, reason, date, status
    val pending = mutable.ArrayBuffer.empty[(String, String, LocalDate, Long)]                     // order, customer, date, amount
    var seq = 0
    val totalDays = ChronoUnit.DAYS.between(start, o.asOf).toInt
    // outcome labels per customer: noisy on purpose, so the scores have something real to separate
    val churnedLabel = mutable.Map.empty[String, Boolean]
    val defaultedLabel = mutable.Map.empty[String, Boolean]
    for c <- customers do
      // churners stop anywhere from 4 months ago to 4 months from now, after a slide of 3-6 months: the ones still buying
      // today are the early-warning cases. A fifth of them slide gently (volume halves, no dispute spike).
      val stopAt = if c.archetype == "churning" then Some(o.asOf.plusDays(120 - rng.nextInt(240).toLong)) else None
      val slideFrom = stopAt.map(_.minusDays(90 + rng.nextInt(90).toLong))
      val gentle = c.archetype == "churning" && rng.nextDouble() < 0.2
      // deteriorating customers start paying later 2-7 months ago, at different speeds; mild ones may well recover
      val worsenFrom = if c.archetype == "deteriorating" then Some(o.asOf.minusDays(60 + rng.nextInt(150).toLong)) else None
      val severity = if c.archetype == "deteriorating" then 0.25 + rng.nextDouble() * 0.9 else 0.0
      // one healthy customer in ten has a seasonal dip in the last 6 months (fewer, smaller orders) and comes back
      val dipFrom = if (c.archetype == "steady" || c.archetype == "growing") && rng.nextDouble() < 0.1 then Some(o.asOf.minusDays(40 + rng.nextInt(140).toLong)) else None
      churnedLabel(c.id) = c.archetype match
        case "churning" => !gentle || rng.nextDouble() < 0.6
        case "steady" | "growing" => rng.nextDouble() < 0.03 // lost for reasons the data can't show (acquired, new buyer)
        case _ => rng.nextDouble() < 0.06
      defaultedLabel(c.id) = c.archetype match
        case "deteriorating" => severity > 0.5 || rng.nextDouble() < 0.3
        case "slow_payer" => rng.nextDouble() < 0.12
        case _ => rng.nextDouble() < 0.01
      var d = start.plusDays(rng.nextInt(c.gapDays).toLong)
      while d.isBefore(o.asOf) && stopAt.forall(d.isBefore) do
        val dip = dipFrom.exists(f => d.isAfter(f) && d.isBefore(f.plusDays(75)))
        val monthIdx = ChronoUnit.DAYS.between(start, d) / 30.0
        val trend = c.archetype match
          case "growing" => math.pow(1.03, monthIdx)
          case "churning" =>
            slideFrom.filter(d.isAfter).map { s =>
              val span = ChronoUnit.DAYS.between(s, stopAt.get).toDouble
              (1.0 - ChronoUnit.DAYS.between(s, d) / span * (if gentle then 0.5 else 1.0)).max(0.1)
            }.getOrElse(1.0)
          case _ => if dip then 0.6 else 1.0
        val amount = (c.baseMonthly * c.gapDays / 30.0 * trend * (0.75 + rng.nextDouble() * 0.5)).toLong.max(5_000_00L) / 100 * 100
        val taxable = amount * 100 / 118
        seq += 1
        val id = f"$code-INV-$seq%07d"
        val order = f"$code-SO-$seq%07d"
        val due = d.plusDays(c.termsDays.toLong)
        // how late this invoice gets paid, by behaviour
        val late = c.archetype match
          case "slow_payer" => 12 + rng.nextInt(25)
          case "deteriorating" =>
            worsenFrom.filter(d.isAfter).map(w => 3 + (ChronoUnit.DAYS.between(w, d) * 0.6 * severity).toInt + rng.nextInt(12)).getOrElse(rng.nextInt(6))
          case "churning" if slideFrom.exists(d.isAfter) => 5 + rng.nextInt(20)
          case _ => rng.nextInt(9) - 3
        val paidDate = due.plusDays(late.toLong)
        val disputeRate = if c.archetype == "churning" && !gentle && slideFrom.exists(d.minusDays(60).isAfter) then 0.3 else 0.05
        val ded = if rng.nextDouble() < disputeRate then amount * (2 + rng.nextInt(6)) / 100 else 0L
        val paid = !paidDate.isAfter(o.asOf.minusDays(1))
        invoices += Inv(id, c.id, d, due, amount, taxable, if paid then 0L else amount, Option.when(paid)(paidDate), order)
        if ded > 0 && paid then
          deductions += ((id, s"PAY-$id", ded, Vector("PROMO", "SHORT", "PRICE", "DAMAGE")(rng.nextInt(4)), paidDate,
            if ChronoUnit.DAYS.between(paidDate, o.asOf) > 45 then "resolved" else "open"))
        d = d.plusDays((c.gapDays * (0.7 + rng.nextDouble() * 0.6) * (if dip then 1.4 else 1.0)).toLong.max(3))
      // a new order waiting for a credit decision, for a third of the customers still buying
      if stopAt.forall(_.isAfter(o.asOf)) && rng.nextDouble() < 0.33 then
        seq += 1
        pending += ((f"$code-SO-$seq%07d", c.id, o.asOf, (c.baseMonthly * c.gapDays / 30.0 * (0.8 + rng.nextDouble() * 0.9)).toLong / 100 * 100))

    // credit limits: about two months of business, set when the relationship was healthy
    val limits = customers.map(c => c.id -> (c.baseMonthly * (if c.archetype == "growing" then 2 else 3)).max(5_00_000_00L) / 1_00_000_00 * 1_00_000_00).toMap

    // ---------- today's receipts, as bank files ----------
    val openByCust = invoices.filter(i => i.open > 0 && i.due.isAfter(o.asOf.minusDays(20))).groupBy(_.cust)
    val payable = customers.filter(c => c.archetype != "deteriorating" && c.archetype != "churning" && openByCust.contains(c.id))
    val chosen = rng.shuffle(payable).take(o.receipts)
    val camt = new StringBuilder; val mt940 = new StringBuilder; val csv = new StringBuilder; val upi = ujson.Arr()
    val gold = ujson.Arr()
    val gate = 2_00_00_000_00L // ₹2 crore: the gateway holds bigger postings for approval
    var mtTotal = 0L
    for (c, k) <- chosen.zipWithIndex do
      val inv = openByCust(c.id).minBy(_.date)
      // realistic shapes: NEFT UTR 16 characters, RTGS UTR 22
      val utr = if k % 2 == 0 then f"SYNBN${o.asOf.toString.drop(2).replace("-", "")}${k + 1}%05d" else f"SYNBR${o.asOf.toString.replace("-", "")}${k + 1}%09d"
      val roll = rng.nextDouble()
      // what the customer actually sends, and what the agent should conclude
      val (amount, exc, apps, fmt) =
        if roll < 0.15 && c.tdsBps > 0 then
          val t = Seed.tds(inv.taxable, c.tdsBps)
          (inv.amount - t, "tds_withheld", List((inv, inv.amount - t, t, Some("TDS194Q"))), "camt_tds")
        else if roll < 0.20 then (inv.amount, "no_remittance", List((inv, inv.amount, 0L, None)), "csv_noref")
        else if inv.amount <= 1_00_000_00L && roll < 0.35 then (inv.amount, "clean", List((inv, inv.amount, 0L, None)), "upi")
        else (inv.amount, "clean", List((inv, inv.amount, 0L, None)), Vector("camt", "mt940", "csv")(k % 3))
      val ref = if fmt == "upi" then f"6349${k + 1}%08d" else utr
      fmt match
        case "camt" | "camt_tds" =>
          val tdsAmt = apps.head._3
          val strd = s"""<Strd><RfrdDocInf><Tp><CdOrPrtry><Cd>CINV</Cd></CdOrPrtry></Tp><Nb>${inv.id}</Nb></RfrdDocInf><RfrdDocAmt><DuePyblAmt Ccy="INR">${Seed.money(inv.amount)}</DuePyblAmt>""" +
            (if tdsAmt > 0 then s"""<TaxAmt><Tp><Cd>TDS194Q</Cd></Tp><Amt Ccy="INR">${Seed.money(tdsAmt)}</Amt></TaxAmt>""" else "") +
            s"""<RmtdAmt Ccy="INR">${Seed.money(amount)}</RmtdAmt></RfrdDocAmt></Strd>"""
          camt ++= s"""<Ntry><Amt Ccy="INR">${Seed.money(amount)}</Amt><CdtDbtInd>CRDT</CdtDbtInd><Sts><Cd>BOOK</Cd></Sts><BookgDt><Dt>${o.asOf}</Dt></BookgDt><ValDt><Dt>${o.asOf}</Dt></ValDt>
<BkTxCd><Prtry><Cd>${if amount >= 2_00_000_00L then "RTGS" else "NEFT"}</Cd></Prtry></BkTxCd><NtryDtls><TxDtls><Refs><EndToEndId>NOTPROVIDED</EndToEndId><ClrSysRef>$ref</ClrSysRef></Refs>
<RltdPties><Dbtr><Pty><Nm>${xmlEsc(c.name.toUpperCase)}</Nm></Pty></Dbtr><CdtrAcct><Id><Othr><Id>${c.va}</Id></Othr></Id></CdtrAcct></RltdPties><RmtInf>$strd</RmtInf></TxDtls></NtryDtls></Ntry>
"""
        case "mt940" =>
          mtTotal += amount
          mt940 ++= s":61:${o.asOf.toString.drop(2).replace("-", "")}${o.asOf.toString.drop(5).replace("-", "")}C${Seed.swiftMoney(amount)}NTRF$ref\n:86:NEFT-$ref-${c.name.toUpperCase}-${inv.id}\n"
        case "csv" =>
          csv ++= s"""${dmy(o.asOf)},NEFT-$ref-${c.name.toUpperCase}-${inv.id},$ref,${dmy(o.asOf)},,"${Seed.inr(amount)}",\n"""
        case "csv_noref" =>
          csv ++= s"""${dmy(o.asOf)},RTGS-$ref-${c.name.toUpperCase},$ref,${dmy(o.asOf)},,"${Seed.inr(amount)}",\n"""
        case "upi" =>
          upi.arr += ujson.Obj("rrn" -> ref, "amount" -> Seed.money(amount), "payerVpa" -> s"${c.id.toLowerCase}@okhdfcbank", "payerName" -> c.name.toUpperCase,
            "payeeVpa" -> s"${t}@hdfcbank", "txnRef" -> inv.id, "txnNote" -> "invoice payment", "status" -> "SUCCESS", "txnDate" -> s"${o.asOf}T11:00:00+05:30")
      // no remittance: the agent may find the invoice by amount but must not post on its own
      val disposition = if exc == "no_remittance" then "needs_review" else if amount >= gate then "awaiting_approval" else "posted"
      gold.arr += ujson.Obj("tenant" -> t, "bank_ref" -> ref, "scenario" -> s"synth_$fmt", "exception_type" -> exc, "disposition" -> disposition,
        "applications" -> ujson.Arr.from(apps.map { case (i, a, d, r) => appJson(i, a, d, r) }))

    // ---------- vendors and bills ----------
    val vendorRows = (1 to o.vendors).map { k =>
      val bank = banks(rng.nextInt(banks.size))
      val (sec, rate) = Vector(("194C", 200), ("194C", 100), ("194J", 1000), ("194Q", 10), ("", 0))(rng.nextInt(5))
      (f"$code-V$k%04d", s"${firsts(rng.nextInt(firsts.size))} ${Vector("Packaging", "Logistics", "Ingredients", "Print Works", "Facility Services", "Cold Chain", "Consultants")(rng.nextInt(7))} ${suffixes(rng.nextInt(suffixes.size))}".trim,
        f"${rng.nextLong().abs % 1_000_000_000_000L}%012d", f"${bank}0${rng.nextInt(1_000_000)}%06d", sec, rate, rng.nextDouble() > 0.03)
    }
    val bills = mutable.ArrayBuffer.empty[(String, String, String, LocalDate, LocalDate, Long, Long, Long, String)]
    for (v, k) <- vendorRows.zipWithIndex; j <- 1 to (3 + rng.nextInt(12)) do
      val billDate = o.asOf.minusDays(rng.nextInt(90).toLong)
      val due = billDate.plusDays(Vector(15, 30, 45)(rng.nextInt(3)).toLong)
      val taxable = (math.exp(math.log(20_000.0) + rng.nextGaussian().abs * 1.3) * 100).toLong.min(50_00_000_00L) / 100 * 100
      val gross = taxable * 118 / 100
      val paid = due.isBefore(o.asOf.minusDays(3)) && rng.nextDouble() < 0.9
      bills += ((f"$code-B${bills.size + 1}%06d", v._1, s"${v._1.takeRight(5)}/${j}", billDate, due, taxable, gross, if paid then 0L else gross,
        if paid then "paid" else if rng.nextDouble() < 0.03 then "on_hold" else "approved"))

    // ---------- write ----------
    Db.use { db =>
      db.setAutoCommit(false)
      for sql <- List(
          "DELETE FROM detected_payments WHERE tenant_id=?", "DELETE FROM payment_keys WHERE tenant_id=?", "DELETE FROM intake_messages WHERE tenant_id=?",
          "DELETE FROM risk_scores WHERE tenant_id=?", "DELETE FROM synth_labels WHERE tenant_id=?", "DELETE FROM orders WHERE tenant_id=?",
          "DELETE FROM run_trace WHERE tenant_id=?", "DELETE FROM approvals WHERE subject IN (SELECT case_id FROM cases WHERE tenant_id=?) OR subject IN (SELECT run_id FROM payment_runs WHERE tenant_id=?)",
          "DELETE FROM cases WHERE tenant_id=?", "DELETE FROM events WHERE tenant_id=?", "DELETE FROM tds_payable WHERE tenant_id=?",
          "DELETE FROM payment_lines WHERE payment_id IN (SELECT payment_id FROM payments WHERE tenant_id=?)", "DELETE FROM payments WHERE tenant_id=?",
          "DELETE FROM payment_runs WHERE tenant_id=?", "DELETE FROM bills WHERE tenant_id=?", "DELETE FROM vendors WHERE tenant_id=?",
          "DELETE FROM document_templates WHERE tenant_id=?", "DELETE FROM bank_charges WHERE tenant_id=?", "DELETE FROM tds_receivable WHERE tenant_id=?",
          "DELETE FROM deductions WHERE tenant_id=?", "DELETE FROM applications WHERE posting_id IN (SELECT posting_id FROM postings WHERE tenant_id=?)",
          "DELETE FROM postings WHERE tenant_id=?", "DELETE FROM invoice_lines WHERE invoice_id IN (SELECT invoice_id FROM invoices WHERE tenant_id=?)",
          "DELETE FROM invoices WHERE tenant_id=?", "DELETE FROM payer_ids WHERE tenant_id=?", "DELETE FROM customers WHERE tenant_id=?",
          "DELETE FROM tenant_bank_accounts WHERE tenant_id=?", "DELETE FROM tenants WHERE tenant_id=?") do
        Db.exec(db, sql, Seq.fill(sql.count(_ == '?'))(t)*)
      Db.exec(db, "INSERT INTO tenants(tenant_id, name, country, base_currency, gstin, pan, address_line1, city, pin, state_code, upi_vpa, brand_color, invoice_terms) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
        t, s"Synthetic Foods ${code} Pvt Ltd", "IN", "INR", gstin(rng, "27"), pan(rng, 'C'), "Plot 12, MIDC Chakan", "Pune", "410501", "27", s"$t@hdfcbank", "#245c3a",
        "Payment due as per terms. Quote the invoice number in your NEFT/RTGS/UPI remarks.")
      Db.exec(db, "INSERT INTO tenant_bank_accounts(tenant_id, account_id, bank_name, account_no, bank_id, currency, channel, payment_format, is_default_for_payments) VALUES (?,?,?,?,?,?,?,?,?)",
        t, "hdfc-current", "HDFC Bank", "50200077776666", "HDFC0000001", "INR", "h2h_sftp", "pain.001", true)
      val cm = CopyManager(db.unwrap(classOf[BaseConnection]))
      def copy(table: String, cols: String, rows: Iterable[Seq[Any]]): Unit =
        val sb = new StringBuilder
        rows.foreach(r => sb ++= r.map(csvCell).mkString(",") += '\n')
        cm.copyIn(s"COPY $table($cols) FROM STDIN WITH (FORMAT csv, NULL '\\N')", java.io.StringReader(sb.toString))
      copy("customers", "customer_id, tenant_id, name, gstin, city, state_code, country, tds_rates_bps, credit_limit_cents, segment, onboarded_on",
        customers.map(c => Seq(c.id, t, c.name, c.gstin, c.city, c.state, "IN", if c.tdsBps > 0 then s"{${c.tdsBps}}" else "{}", limits(c.id), c.segment, start)))
      copy("payer_ids", "tenant_id, kind, value, customer_id",
        customers.flatMap(c => Seq(Seq(t, "virtual_account", c.va, c.id), Seq(t, "vpa", s"${c.id.toLowerCase}@okhdfcbank", c.id), Seq(t, "name", c.name.toUpperCase, c.id))))
      copy("invoices", "invoice_id, tenant_id, customer_id, currency, amount_cents, taxable_cents, open_cents, invoice_date, due_date, order_id, paid_at",
        invoices.map(i => Seq(i.id, t, i.cust, "INR", i.amount, i.taxable, i.open, i.date, i.due, i.order, i.paidAt.orNull)))
      copy("orders", "order_id, tenant_id, customer_id, order_date, currency, amount_cents, status",
        invoices.map(i => Seq(i.order, t, i.cust, i.date.minusDays(1), "INR", i.amount, "invoiced")) ++ pending.map((id, c, d, a) => Seq(id, t, c, d, "INR", a, "pending_credit")))
      copy("deductions", "tenant_id, payment_ref, invoice_id, amount_cents, reason_code, status, created_at",
        deductions.map((i, p, a, r, d, s) => Seq(t, p, i, a, r, s, d)))
      copy("synth_labels", "tenant_id, customer_id, archetype, churned, defaulted",
        customers.map(c => Seq(t, c.id, c.archetype, churnedLabel(c.id), defaultedLabel(c.id))))
      copy("vendors", "vendor_id, tenant_id, name, country, currency, account_no, bank_id, tds_section, tds_rate_bps, bank_verified",
        vendorRows.map((id, n, acct, ifsc, sec, rate, ok) => Seq(id, t, n, "IN", "INR", acct, ifsc, if sec.isEmpty then null else sec, rate, ok)))
      copy("bills", "bill_id, tenant_id, vendor_id, vendor_bill_no, bill_date, due_date, currency, gross_cents, taxable_cents, open_cents, status",
        bills.map((id, v, no, bd, due, tx, gr, open, st) => Seq(id, t, v, no, bd, due, "INR", gr, tx, open, st)))
      db.commit()
    }

    // bank files for today's receipts
    val dir = Path.of(Config.dataDir, "inbox", t)
    Files.createDirectories(dir)
    Option(dir.toFile.listFiles()).foreach(_.foreach(_.delete()))
    val day = o.asOf.toString.replace("-", "")
    if camt.nonEmpty then Files.writeString(dir.resolve(s"hdfc-camt054-$day.xml"), s"""<?xml version="1.0" encoding="UTF-8"?>
<Document xmlns="urn:iso:std:iso:20022:tech:xsd:camt.054.001.08"><BkToCstmrDbtCdtNtfctn><GrpHdr><MsgId>SYN-NTF-$day</MsgId><CreDtTm>${o.asOf}T18:00:00</CreDtTm></GrpHdr>
<Ntfctn><Id>N1</Id><Acct><Id><Othr><Id>50200077776666</Id></Othr></Id></Acct>
$camt</Ntfctn></BkToCstmrDbtCdtNtfctn></Document>
""")
    if mt940.nonEmpty then
      val yymmdd = o.asOf.toString.drop(2).replace("-", "")
      Files.writeString(dir.resolve(s"hdfc-mt940-$day.sta"), s"""{1:F01SYNTHINBBXXX0000000000}{2:O940}{4:
:20:STMT$day
:25:50200077776666
:28C:00001/001
:60F:C${yymmdd}INR0,00
$mt940:62F:C${yymmdd}INR${Seed.swiftMoney(mtTotal)}
-}
""")
    if csv.nonEmpty then Files.writeString(dir.resolve(s"hdfc-netbanking-$day.csv"),
      s"Date,Narration,Chq./Ref.No.,Value Dt,Withdrawal Amt.,Deposit Amt.,Closing Balance\n$csv")
    if upi.arr.nonEmpty then Files.writeString(dir.resolve(s"hdfc-upi-$day.upi.json"), ujson.write(upi, indent = 1))
    Files.writeString(Path.of(Config.dataDir, s"gold-$t.json"), ujson.write(ujson.Obj("cases" -> gold), indent = 1))

    val byArch = customers.groupBy(_.archetype).view.mapValues(_.size).toList.sortBy(-_._2)
    println(f"  ${invoices.size}%,d invoices (${invoices.count(_.open > 0)}%,d open), ${deductions.size}%,d deductions, ${pending.size}%,d orders pending credit")
    println(s"  customers by behaviour: ${byArch.map((a, n) => s"$a $n").mkString(", ")}")
    println(f"  ${chosen.size}%,d receipts in ${dir.toFile.listFiles().length} bank files -> $dir (gold: gold-$t.json)")
    println(f"  ${vendorRows.size}%,d vendors, ${bills.size}%,d bills (${bills.count(_._8 > 0)}%,d open)")
    Intake.baseline(t, "system:synth") // bulk-loaded receipts: `cash run` reads them; detection reacts to new arrivals

  private def appJson(i: Inv, applied: Long, ded: Long, reason: Option[String]) =
    ujson.Obj("invoice_id" -> i.id, "applied_cents" -> applied, "deduction_cents" -> ded, "reason_code" -> reason.map(ujson.Str(_)).getOrElse(ujson.Null))
  private def dmy(d: LocalDate) = f"${d.getDayOfMonth}%02d/${d.getMonthValue}%02d/${d.getYear % 100}%02d"
  private def xmlEsc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
  private def csvCell(v: Any): String = v match
    case null => "\\N"
    case s: String => "\"" + s.replace("\"", "\"\"") + "\""
    case other => other.toString

  /** How well the scores rank the outcomes planted in the data: ROC AUC of churn score against the churned label and of
    * credit score against the defaulted label, plus band counts. Labels are noisy on purpose (gentle churners, seasonal dips,
    * mild deterioration, losses the data can't show), so a perfect score is not possible. Synthetic labels: a sanity check, not a real-world validation. */
  def evaluateRisk(tenant: String): Boolean =
    val rows = Db.use(db => Db.rows(db,
      "SELECT l.archetype, l.churned, l.defaulted, r.churn_score, r.credit_score, r.churn_band, r.credit_band FROM synth_labels l JOIN risk_scores r USING (tenant_id, customer_id) WHERE l.tenant_id=?", tenant)(r =>
      (r.getString(1), r.getBoolean(2), r.getBoolean(3), r.getDouble(4), r.getDouble(5), r.getString(6), r.getString(7))))
    if rows.isEmpty then { println(s"no scored customers with labels for $tenant: run `risk score --tenant $tenant` first"); return false }
    def auc(pos: Seq[Double], neg: Seq[Double]): Double =
      if pos.isEmpty || neg.isEmpty then Double.NaN
      else
        val all = (pos.map(_ -> 1) ++ neg.map(_ -> 0)).sortBy(_._1)
        // rank-sum (Mann-Whitney) with average ranks for ties
        val ranks = mutable.ArrayBuffer.empty[Double]
        var i = 0
        while i < all.size do
          var j = i
          while j + 1 < all.size && all(j + 1)._1 == all(i)._1 do j += 1
          val avg = (i + j) / 2.0 + 1
          for _ <- i to j do ranks += avg
          i = j + 1
        val rankPos = all.indices.filter(all(_)._2 == 1).map(ranks(_)).sum
        (rankPos - pos.size * (pos.size + 1) / 2.0) / (pos.size.toDouble * neg.size)
    val churnAuc = auc(rows.filter(_._2).map(_._4), rows.filterNot(_._2).map(_._4))
    val creditAuc = auc(rows.filter(_._3).map(_._5), rows.filterNot(_._3).map(_._5))
    println(f"risk scores for $tenant (${rows.size}%,d customers with synthetic labels)")
    println(f"  churn score vs churned label:   AUC $churnAuc%.3f")
    println(f"  credit score vs defaulted label: AUC $creditAuc%.3f")
    def pr(label: ((String, Boolean, Boolean, Double, Double, String, String)) => Boolean, band: ((String, Boolean, Boolean, Double, Double, String, String)) => String) =
      val flagged = rows.filter(r => band(r) == "high")
      val pos = rows.count(label)
      (100.0 * flagged.count(label) / flagged.size.max(1), 100.0 * flagged.count(label) / pos.max(1), pos)
    val (cp, cr, cn) = pr(_._2, _._6); val (dp, dr, dn) = pr(_._3, _._7)
    println(f"  churn high band:  precision $cp%5.1f%%  recall $cr%5.1f%%  ($cn%d customers labelled churned)")
    println(f"  credit high band: precision $dp%5.1f%%  recall $dr%5.1f%%  ($dn%d customers labelled defaulted)")
    println("  bands by behaviour (churn high / credit high):")
    for (a, rs) <- rows.groupBy(_._1).toList.sortBy(_._1) do
      println(f"    $a%-14s ${rs.size}%5d customers   churn high ${100.0 * rs.count(_._6 == "high") / rs.size}%5.1f%%   credit high ${100.0 * rs.count(_._7 == "high") / rs.size}%5.1f%%")
    // About a quarter of the positive labels can't be seen in the data (churners whose slide hasn't started, losses for
    // outside reasons, defaults by customers who pay normally), which caps a perfect ranker near 0.85-0.9.
    val ok = churnAuc >= 0.75 && creditAuc >= 0.75 && cp >= 80 && dp >= 80
    println(if ok then "RISK GATE: PASS (AUC >= 0.75 and high-band precision >= 80% on both)"
            else "RISK GATE: FAIL (needs AUC >= 0.75 and high-band precision >= 80% on both)")
    ok
