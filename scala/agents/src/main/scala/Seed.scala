package i2c.agents

import java.nio.file.{Files, Path}
import java.time.LocalDate
import scala.collection.mutable

/** Synthetic data for two tenants, deterministic (same seed, same data), with a labelled gold set.
  *
  *  acme-us  Acme Foods Inc (USD): the original lockbox slice, BAI2 + EDI 820, 29 payments.
  *  acme-in  Acme Foods India Pvt Ltd (INR + USD export): receipts from Indian and international rails in every
  *           supported format (camt.052/053/054, MT940, MT103, UPI notifications, HDFC- and SBI-style CSV/TSV),
  *           with TDS, bank charges, a promotion short-pay, an unknown payer, a duplicate report and a large RTGS;
  *           plus AP vendors and bills for a payment run (TDS 194C/194J, NEFT/RTGS/UPI/SWIFT, an unverified vendor).
  *
  * Writes DATA_DIR/inbox/<tenant>/ files, DATA_DIR/gold.json, DATA_DIR/gold_ap.json, and the Postgres rows.
  */
object Seed:
  // ---------- invoice arithmetic, kept identical to compute-mcp gst::compute ----------
  final case class Line(desc: String, hsn: String, qty: Long, unit: String, price: Long, rateBps: Int)
  private def roundDiv(n: Long, d: Long): Long = (n + d / 2) / d
  /** (taxable, total) for lines. regime: intra_state | inter_state | export | non_gst */
  def totals(lines: Seq[Line], regime: String, roundOff: Boolean): (Long, Long) =
    val taxable = lines.map(l => l.qty * l.price).sum
    val tax = lines.map { l =>
      val t = l.qty * l.price
      regime match
        case "intra_state" => 2 * roundDiv(t * l.rateBps, 20_000)
        case "export" => 0L
        case _ => roundDiv(t * l.rateBps, 10_000)
    }.sum
    val raw = taxable + tax
    (taxable, if roundOff then roundDiv(raw, 100) * 100 else raw)

  /** TDS on taxable value, nearest rupee: same rule as the Rust matcher and erp-ap. */
  def tds(taxable: Long, bps: Int): Long = ((((BigInt(taxable) * bps + 5000) / 10000) + 50) / 100 * 100).toLong

  def money(c: Long): String = f"${c / 100}.${c % 100}%02d"
  def swiftMoney(c: Long): String = f"${c / 100},${c % 100}%02d"
  def inr(c: Long): String = // 1,23,456.78
    val w = (c / 100).toString
    val head = if w.length > 3 then w.dropRight(3).reverse.grouped(2).map(_.reverse).toList.reverse.mkString(",") + "," + w.takeRight(3) else w
    f"$head.${c % 100}%02d"

  final case class Inv(id: String, tenant: String, customer: String, currency: String, amount: Long, taxable: Long,
                       date: LocalDate, due: LocalDate, lines: Seq[Line])
  final case class Gold(tenant: String, ref: String, scenario: String, exception: String, disposition: String, apps: Seq[ujson.Obj])

  private def app(i: Inv, applied: Long, ded: Long = 0, reason: Option[String] = None): ujson.Obj =
    ujson.Obj("invoice_id" -> i.id, "applied_cents" -> applied, "deduction_cents" -> ded, "reason_code" -> reason.map(ujson.Str(_)).getOrElse(ujson.Null))

  // ---------- acme-us: the original lockbox scenarios ----------
  private val usCustomers = List("RTL-001" -> "Northwind Grocers", "RTL-002" -> "Bluebird Markets", "RTL-003" -> "Cedar Value Stores",
    "RTL-004" -> "Harbor Foods", "RTL-005" -> "Summit Mart")
  private val reasons = List("PROMO", "SHORT", "PRICE", "OTIF")

  final case class UsPay(ref: String, cust: String, amount: Long, edi: Option[String])

  private def transpose(ref: String, rng: scala.util.Random): String =
    val idx = (0 until ref.length - 1).filter(i => ref(i).isDigit && ref(i + 1).isDigit && ref(i) != ref(i + 1))
    val i = idx(rng.nextInt(idx.size))
    ref.take(i) + ref(i + 1) + ref(i) + ref.drop(i + 2)

  private def edi820(ref: String, cust: String, name: String, lines: Seq[(String, Long, Long, Seq[(Long, String)])]): String =
    val segs = mutable.ListBuffer("ISA*00*          *00*          *ZZ*RETAILER       *ZZ*SUPPLIER       *261215*0800*U*00401*000000001*0*P*>",
      "GS*RA*RETAILER*SUPPLIER*20261215*0800*1*X*004010", "ST*820*0001",
      s"BPR*C*${money(lines.map(_._2).sum)}*C*ACH*CTX", s"TRN*1*$ref", s"N1*PR*$name*91*$cust", "ENT*1")
    for (r, paid, invAmt, adx) <- lines do
      segs += s"RMR*IV*$r*PI*${money(paid)}*${money(invAmt)}"
      adx.foreach((a, why) => segs += s"ADX*-${money(a)}*$why")
    segs += s"SE*${segs.size - 1}*0001"; segs += "GE*1*1"; segs += "IEA*1*000000001"
    segs.mkString("~\n") + "~\n"

  def buildUs(): (List[Inv], List[UsPay], List[Gold]) =
    val rng = scala.util.Random(7)
    val invoices = mutable.ListBuffer.empty[Inv]
    val ids = mutable.Set.empty[String]
    def newInv(cust: String, cents: Long = 0): Inv =
      var id = ""
      while { id = s"INV-${10000 + rng.nextInt(90000)}"; ids.contains(id) } do ()
      ids += id
      val c = if cents > 0 then cents else 200_000L + rng.nextInt(5_800_000)
      val inv = Inv(id, "acme-us", cust, "USD", c, c, LocalDate.of(2026, 11, 1), LocalDate.of(2026, 12, 1).plusDays(rng.nextInt(31)), Nil)
      invoices += inv; inv
    def take(c: String, n: Int) = List.fill(n)(newInv(c))
    val pays = mutable.ListBuffer.empty[UsPay]
    val gold = mutable.ListBuffer.empty[Gold]
    var n = 0
    type L = (String, Long, Long, Seq[(Long, String)])
    def line(i: Inv, paid: Long = -1, adx: Seq[(Long, String)] = Nil, ref: String = ""): L =
      (if ref.isEmpty then i.id else ref, if paid < 0 then i.amount else paid, i.amount, adx)
    def pay(c: String, amount: Long, lines: Seq[L], scenario: String, exc: String, disp: String, apps: Seq[ujson.Obj], remit: Boolean = true): Unit =
      n += 1
      val ref = f"BREF$n%04d"
      pays += UsPay(ref, c, amount, if remit then Some(edi820(ref, c, usCustomers.toMap.apply(c), lines)) else None)
      gold += Gold("acme-us", ref, scenario, exc, disp, apps)
    val custs = usCustomers.map(_._1)
    def pick() = custs(rng.nextInt(custs.size))
    for _ <- 1 to 8 do
      val c = pick(); val invs = take(c, 1 + rng.nextInt(3))
      pay(c, invs.map(_.amount).sum, invs.map(line(_)), "clean", "clean", "posted", invs.map(i => app(i, i.amount)))
    for _ <- 1 to 6 do
      val c = pick(); val invs = take(c, 2 + rng.nextInt(3))
      val ls = mutable.ListBuffer.empty[L]; val as = mutable.ListBuffer.empty[ujson.Obj]
      for (i, k) <- invs.zipWithIndex do
        if k < 2 && rng.nextDouble() < 0.8 then
          val ded = i.amount * (2 + rng.nextInt(9)) / 100; val why = reasons(rng.nextInt(reasons.size))
          ls += line(i, i.amount - ded, Seq(ded -> why)); as += app(i, i.amount - ded, ded, Some(why))
        else { ls += line(i); as += app(i, i.amount) }
      if as.forall(_("deduction_cents").num == 0) then
        val i = invs.head; val ded = i.amount / 20
        ls(0) = line(i, i.amount - ded, Seq(ded -> "PROMO")); as(0) = app(i, i.amount - ded, ded, Some("PROMO"))
      pay(c, ls.map(_._2).sum, ls.toList, "short_pay", "short_pay", "posted", as.toList)
    for _ <- 1 to 3 do
      val c = pick(); val invs = take(c, 2)
      var bad = transpose(invs.head.id, rng)
      while ids.contains(bad) do bad = transpose(invs.head.id, rng)
      val ls = List(line(invs.head, ref = bad), line(invs(1)))
      pay(c, ls.map(_._2).sum, ls, "transposed_ref", "clean", "posted", invs.map(i => app(i, i.amount)))
    for _ <- 1 to 3 do
      val c = pick(); val i = take(c, 1).head; val half = i.amount / 2
      pay(c, half, List(line(i, half)), "partial", "partial", "posted", List(app(i, half)))
    for _ <- 1 to 2 do
      val c = pick(); val i = take(c, 1).head
      pay(c, i.amount + 15_000, List(line(i)), "overpayment", "overpayment", "needs_review", List(app(i, i.amount)))
    for _ <- 1 to 3 do
      val c = pick(); val invs = take(c, 1 + rng.nextInt(2))
      pay(c, invs.map(_.amount).sum, Nil, "no_remittance", "no_remittance", "needs_review", invs.map(i => app(i, i.amount)), remit = false)
    for _ <- 1 to 2 do
      val c = pick()
      pay(c, 100_000L + rng.nextInt(800_000) + 37, Nil, "unmatched", "unmatched", "needs_review", Nil, remit = false)
    { val c = pick(); take(c, 1)
      pay(c, 123_456, List(("INV-00001", 123_456L, 123_456L, Nil)), "unknown_invoice", "unmatched", "needs_review", Nil) }
    // the $487,310.42 payment: 11 invoices, promotion and shortage deductions, one transposed number
    { val c = "RTL-001"; val target = 48_731_042L; val invs = take(c, 10)
      val ls = mutable.ListBuffer.empty[L]; val as = mutable.ListBuffer.empty[ujson.Obj]
      for (i, k) <- invs.zipWithIndex do
        val (ded, why) = k match { case 2 => (i.amount * 6 / 100, Some("PROMO")); case 5 => (i.amount * 3 / 100, Some("SHORT")); case _ => (0L, None) }
        ls += line(i, i.amount - ded, why.map(w => Seq(ded -> w)).getOrElse(Nil), if k == 7 then transpose(i.id, rng) else "")
        as += app(i, i.amount - ded, ded, why)
      val rest = target - ls.map(_._2).sum
      require(rest > 0, "seed produced invoices larger than the target payment")
      val last = newInv(c, rest)
      ls += line(last); as += app(last, rest)
      while ids.contains(ls(7)._1) do ls(7) = ls(7).copy(_1 = transpose(invs(7).id, rng))
      pay(c, target, ls.toList, "large_short_pay", "short_pay", "awaiting_approval", as.toList) }
    for c <- custs do take(c, 6)  // open invoices no payment touches
    (invoices.toList, pays.toList, gold.toList)

  def bai2(pays: List[UsPay]): String =
    val total = pays.map(_.amount).sum
    val rows = mutable.ListBuffer("01,BANKOFI2C,SUPPLIER,261216,0800,1,,,2/", "02,SUPPLIER,BANKOFI2C,1,261215,,USD,2/", s"03,000123456789,USD,010,$total,,/")
    pays.foreach(p => rows += s"16,165,${p.amount},0,${p.ref},${p.cust},ACH CREDIT ${usCustomers.toMap.apply(p.cust).toUpperCase}/")
    rows += s"49,$total,${rows.size - 1}/"; rows += s"98,$total,1,${rows.size + 1}/"; rows += s"99,$total,1,${rows.size + 3}/"
    rows.mkString("\n") + "\n"

  // ---------- acme-in: Indian and international rails ----------
  final case class Cust(id: String, name: String, gstin: Option[String], state: Option[String], city: String, pin: String, country: String, tds: Array[Int],
                        payerIds: Seq[(String, String)])
  val inCustomers = List(
    Cust("KIR-001", "Kirana Mart Pvt Ltd", Some("27AABCK1234M1Z2"), Some("27"), "Mumbai", "400001", "IN", Array(10),
      Seq("virtual_account" -> "I2CVA0001", "name" -> "KIRANA MART PVT LTD", "account" -> "000123456789")),
    Cust("SHR-002", "Shree Traders", Some("29AAFCS5678K1Z3"), Some("29"), "Bengaluru", "560002", "IN", Array(10, 100),
      Seq("vpa" -> "shree@okicici", "name" -> "SHREE TRADERS")),
    Cust("MEG-003", "Mega Retail LLP", Some("07AAGFM9012P1Z4"), Some("07"), "New Delhi", "110001", "IN", Array(10),
      Seq("name" -> "MEGA RETAIL LLP", "account" -> "001122334455")),
    Cust("QCK-004", "QuickBasket Commerce Pvt Ltd", Some("29AAACQ3456R1Z5"), Some("29"), "Bengaluru", "560103", "IN", Array(10),
      Seq("virtual_account" -> "I2CVA0004", "name" -> "QUICKBASKET COMMERCE PVT LTD")),
    Cust("GLB-005", "Globex Inc", None, None, "Chicago", "60601", "US", Array(),
      Seq("name" -> "GLOBEX INC")))
  private val catalog = List(
    ("Masala Oats 500g", "19041020", "PCS", 8_500L, 1800), ("Green Tea 100 bags", "09021090", "BOX", 32_000L, 500),
    ("Instant Noodles 70g x12", "19023010", "CTN", 16_800L, 1200), ("Breakfast Cereal 1kg", "19041090", "PCS", 41_000L, 1800),
    ("Basmati Rice 5kg", "10063020", "BAG", 62_500L, 500))

  def buildIn(): (List[Inv], Map[String, String], List[Gold]) =
    val rng = scala.util.Random(11)
    val invs = mutable.ListBuffer.empty[Inv]
    var seq = 1000
    def regime(c: Cust) = if c.country != "IN" then "export" else if c.state.contains("27") then "intra_state" else "inter_state"
    def inv(c: Cust, lines: Seq[Line]): Inv =
      seq += 1
      val ccy = if c.country == "IN" then "INR" else "USD"
      val (taxable, total) = totals(lines, regime(c), roundOff = ccy == "INR")
      val i = Inv(s"INV-IN-$seq", "acme-in", c.id, ccy, total, taxable, LocalDate.of(2026, 11, 20), LocalDate.of(2026, 12, 20), lines)
      invs += i; i
    def randomLines(n: Int, qtyMin: Int, qtySpan: Int) = List.fill(n) {
      val (d, h, u, p, r) = catalog(rng.nextInt(catalog.size)); Line(d, h, qtyMin + rng.nextInt(qtySpan), u, p, r)
    }
    val c = inCustomers.map(x => x.id -> x).toMap
    val f = mutable.LinkedHashMap.empty[String, mutable.StringBuilder]
    def file(name: String) = f.getOrElseUpdate(name, new mutable.StringBuilder)
    val gold = mutable.ListBuffer.empty[Gold]
    def g(ref: String, scn: String, exc: String, disp: String, apps: Seq[ujson.Obj]) = gold += Gold("acme-in", ref, scn, exc, disp, apps)

    // camt.054 entries (HDFC host-to-host notifications), built as XML snippets
    val camt054 = mutable.ListBuffer.empty[String]
    def strd(i: Inv, paid: Long, tdsAmt: Long = 0, adj: Option[(Long, String)] = None) =
      s"""<Strd><RfrdDocInf><Tp><CdOrPrtry><Cd>CINV</Cd></CdOrPrtry></Tp><Nb>${i.id}</Nb></RfrdDocInf><RfrdDocAmt><DuePyblAmt Ccy="INR">${money(i.amount)}</DuePyblAmt>""" +
        adj.map((a, r) => s"""<AdjstmntAmtAndRsn><Amt Ccy="INR">${money(a)}</Amt><CdtDbtInd>DBIT</CdtDbtInd><Rsn>$r</Rsn></AdjstmntAmtAndRsn>""").getOrElse("") +
        (if tdsAmt > 0 then s"""<TaxAmt><Tp><Cd>TDS194Q</Cd></Tp><Amt Ccy="INR">${money(tdsAmt)}</Amt></TaxAmt>""" else "") +
        s"""<RmtdAmt Ccy="INR">${money(paid)}</RmtdAmt></RfrdDocAmt></Strd>"""
    def ntry(amount: Long, rail: String, utr: String, payer: String, va: String, rmt: String) =
      s"""<Ntry><Amt Ccy="INR">${money(amount)}</Amt><CdtDbtInd>CRDT</CdtDbtInd><Sts><Cd>BOOK</Cd></Sts><BookgDt><Dt>2026-12-15</Dt></BookgDt><ValDt><Dt>2026-12-15</Dt></ValDt>
<BkTxCd><Prtry><Cd>$rail</Cd></Prtry></BkTxCd><NtryDtls><TxDtls><Refs><EndToEndId>NOTPROVIDED</EndToEndId><ClrSysRef>$utr</ClrSysRef></Refs>
<RltdPties><Dbtr><Pty><Nm>$payer</Nm></Pty></Dbtr><CdtrAcct><Id><Othr><Id>$va</Id></Othr></Id></CdtrAcct></RltdPties><RmtInf>$rmt</RmtInf></TxDtls></NtryDtls></Ntry>"""

    // S1 NEFT, camt.054 with structured remittance net of 194Q TDS (also reported in the intraday camt.052: a duplicate)
    val s1 = inv(c("KIR-001"), randomLines(2, 200, 400))
    val s1tds = tds(s1.taxable, 10)
    val s1entry = ntry(s1.amount - s1tds, "NEFT", "HDFCN52026121500000101", "KIRANA MART PVT LTD", "I2CVA0001", strd(s1, s1.amount - s1tds, s1tds))
    camt054 += s1entry
    g("HDFCN52026121500000101", "tds_structured", "tds_withheld", "posted", Seq(app(s1, s1.amount - s1tds, s1tds, Some("TDS194Q"))))
    file("hdfc-camt052-20261215-1100.xml") ++= s"""<?xml version="1.0" encoding="UTF-8"?>
<Document xmlns="urn:iso:std:iso:20022:tech:xsd:camt.052.001.08"><BkToCstmrAcctRpt><GrpHdr><MsgId>HDFC-RPT-1</MsgId><CreDtTm>2026-12-15T11:00:00</CreDtTm></GrpHdr>
<Rpt><Id>R1</Id><Acct><Id><Othr><Id>50200012345678</Id></Othr></Id></Acct>$s1entry</Rpt></BkToCstmrAcctRpt></Document>
"""
    // S10 RTGS ₹2+ crore from a quick-commerce customer, structured remittance for three invoices: above the INR gate
    val s10 = List.fill(3)(inv(c("QCK-004"), List(Line("Basmati Rice 5kg", "10063020", 15_000 + rng.nextInt(1000), "BAG", 62_500L, 500))))
    val s10amt = s10.map(_.amount).sum
    camt054 += ntry(s10amt, "RTGS", "UTIBR52026121500000110", "QUICKBASKET COMMERCE PVT LTD", "I2CVA0004", s10.map(i => strd(i, i.amount)).mkString)
    g("UTIBR52026121500000110", "large_rtgs", "clean", "awaiting_approval", s10.map(i => app(i, i.amount)))
    // S11 modern-trade short-pay: promotion deducted, stated in the structured remittance
    val s11 = inv(c("QCK-004"), randomLines(2, 100, 300))
    val promo = s11.taxable * 4 / 100
    camt054 += ntry(s11.amount - promo, "NEFT", "UTIBN52026121500000111", "QUICKBASKET COMMERCE PVT LTD", "I2CVA0004", strd(s11, s11.amount - promo, adj = Some(promo -> "PROMO")))
    g("UTIBN52026121500000111", "promo_short_pay", "short_pay", "posted", Seq(app(s11, s11.amount - promo, promo, Some("PROMO"))))
    file("hdfc-camt054-20261215.xml") ++= s"""<?xml version="1.0" encoding="UTF-8"?>
<Document xmlns="urn:iso:std:iso:20022:tech:xsd:camt.054.001.08"><BkToCstmrDbtCdtNtfctn><GrpHdr><MsgId>HDFC-NTF-1</MsgId><CreDtTm>2026-12-15T18:00:00</CreDtTm></GrpHdr>
<Ntfctn><Id>N1</Id><Acct><Id><Othr><Id>50200012345678</Id></Othr></Id></Acct>${camt054.mkString("\n")}</Ntfctn></BkToCstmrDbtCdtNtfctn></Document>
"""
    // S2 + S3: MT940 statement: NEFT quoting the invoice; UPI collection quoting the invoice; a bank-charge debit
    val s2 = inv(c("MEG-003"), randomLines(2, 100, 300))
    val s3 = inv(c("SHR-002"), randomLines(1, 20, 60))
    file("hdfc-mt940-20261215.sta") ++= s"""{1:F01ACMEINBBAXXX0000000000}{2:O9401800261215HDFCINBBXXXX00000000002612151800N}{4:
:20:STMT20261215
:25:50200012345678
:28C:00350/001
:60F:C261214INR1000000,00
:61:2612151215C${swiftMoney(s2.amount)}NTRFHDFCN52026121500000102
:86:NEFT-HDFCN52026121500000102-MEGA RETAIL LLP-${s2.id}
:61:2612151215C${swiftMoney(s3.amount)}NTRF634912345601
:86:UPI/634912345601/shree@okicici/${s3.id}
:61:2612151215D590,00NCHGNONREF//CHG1215
:86:SMS AND NEFT CHARGES INCL GST
:62F:C261215INR${swiftMoney(1_000_000_00L + s2.amount + s3.amount - 590_00L)}
-}
"""
    g("HDFCN52026121500000102", "neft_reference", "clean", "posted", Seq(app(s2, s2.amount)))
    g("634912345601", "upi_reference_mt940", "clean", "posted", Seq(app(s3, s3.amount)))
    // S4 + S9: UPI notifications from the sponsor bank: one quoting the invoice, one from an unknown payer
    val s4 = inv(c("SHR-002"), randomLines(1, 20, 60))
    file("hdfc-upi-20261215.upi.json") ++= ujson.write(ujson.Arr(
      ujson.Obj("rrn" -> "634912345602", "amount" -> money(s4.amount), "payerVpa" -> "shree@okicici", "payerName" -> "SHREE TRADERS",
        "payeeVpa" -> "acmefoods@hdfcbank", "txnRef" -> s4.id, "txnNote" -> "Order payment", "status" -> "SUCCESS", "txnDate" -> "2026-12-15T12:10:00+05:30"),
      ujson.Obj("rrn" -> "634912345609", "amount" -> "5000.00", "payerVpa" -> "walkin.buyer@ybl", "payerName" -> "R SHARMA",
        "payeeVpa" -> "acmefoods@hdfcbank", "txnRef" -> "", "txnNote" -> "advance", "status" -> "SUCCESS", "txnDate" -> "2026-12-15T13:45:00+05:30"),
      ujson.Obj("rrn" -> "634912345610", "amount" -> "1200.00", "payerVpa" -> "shree@okicici", "status" -> "FAILURE", "txnDate" -> "2026-12-15T14:00:00+05:30")), indent = 2)
    g("634912345602", "upi_notification", "clean", "posted", Seq(app(s4, s4.amount)))
    g("634912345609", "unknown_payer", "unknown_payer", "needs_review", Nil)
    // S5: HDFC-style net-banking CSV, NEFT quoting the invoice, net of 0.1% TDS with no remittance advice
    val s5 = inv(c("KIR-001"), randomLines(2, 200, 400))
    val s5tds = tds(s5.taxable, 10)
    file("hdfc-netbanking-20261216.csv") ++=
      s"""ACME FOODS INDIA PVT LTD
         |Account No : 50200012345678
         |Statement From : 16/12/26 To : 16/12/26
         |
         |Date,Narration,Chq./Ref.No.,Value Dt,Withdrawal Amt.,Deposit Amt.,Closing Balance
         |16/12/26,NEFT-HDFCN52026121600000105-KIRANA MART PVT LTD-${s5.id},HDFCN52026121600000105,16/12/26,,"${inr(s5.amount - s5tds)}","${inr(5_000_000_00L)}"
         |,Closing balance,,,,,"${inr(5_000_000_00L)}"
         |""".stripMargin
    g("HDFCN52026121600000105", "tds_narration_csv", "tds_withheld", "posted", Seq(app(s5, s5.amount - s5tds, s5tds, Some("TDS@10"))))
    // S6: SBI-style TSV, RTGS for two invoices with no reference: amount-only match, never auto-posted
    val s6 = List(inv(c("MEG-003"), randomLines(1, 300, 300)), inv(c("MEG-003"), randomLines(1, 300, 300)))
    file("sbi-statement-20261216.tsv") ++=
      "Txn Date\tValue Date\tDescription\tRef No./Cheque No.\tDebit\tCredit\tBalance\n" +
      s"16 Dec 2026\t16 Dec 2026\tBY TRANSFER-RTGS/SBINR52026121600000106/MEGA RETAIL LLP\tSBINR52026121600000106\t\t${money(s6.map(_.amount).sum)}\t25000000.00\n"
    g("SBINR52026121600000106", "rtgs_no_reference", "no_remittance", "needs_review", s6.map(i => app(i, i.amount)))
    // S7 + S8: export receipts in USD into the EEFC account, SWIFT with $25 charges taken in transit
    val s7 = inv(c("GLB-005"), List(Line("Masala Oats 500g (export)", "19041020", 4000, "PCS", 250L, 0)))
    val s8 = inv(c("GLB-005"), List(Line("Green Tea 100 bags (export)", "09021090", 2000, "BOX", 500L, 0)))
    file("hdfc-eefc-camt053-20261215.xml") ++= s"""<?xml version="1.0" encoding="UTF-8"?>
<Document xmlns="urn:iso:std:iso:20022:tech:xsd:camt.053.001.08"><BkToCstmrStmt><GrpHdr><MsgId>HDFC-STM-USD-1</MsgId><CreDtTm>2026-12-15T23:00:00</CreDtTm></GrpHdr>
<Stmt><Id>S1</Id><Acct><Id><Othr><Id>50200099887766</Id></Othr></Id><Ccy>USD</Ccy></Acct>
<Ntry><Amt Ccy="USD">${money(s7.amount - 2500)}</Amt><CdtDbtInd>CRDT</CdtDbtInd><Sts><Cd>BOOK</Cd></Sts><BookgDt><Dt>2026-12-15</Dt></BookgDt><ValDt><Dt>2026-12-15</Dt></ValDt>
<BkTxCd><Domn><Cd>PMNT</Cd><Fmly><Cd>RCDT</Cd><SubFmlyCd>XBCT</SubFmlyCd></Fmly></Domn></BkTxCd>
<NtryDtls><TxDtls><Refs><UETR>8a562c67-ca16-48ba-b074-65581be6f107</UETR></Refs><AmtDtls><TxAmt><Amt Ccy="USD">${money(s7.amount - 2500)}</Amt></TxAmt></AmtDtls>
<Chrgs><Rcrd><Amt Ccy="USD">25.00</Amt></Rcrd></Chrgs><RltdPties><Dbtr><Pty><Nm>Globex Inc</Nm></Pty></Dbtr></RltdPties>
<RltdAgts><DbtrAgt><FinInstnId><BICFI>CHASUS33</BICFI></FinInstnId></DbtrAgt></RltdAgts><RmtInf><Ustrd>${s7.id}</Ustrd></RmtInf></TxDtls></NtryDtls></Ntry>
</Stmt></BkToCstmrStmt></Document>
"""
    g("8a562c67-ca16-48ba-b074-65581be6f107", "swift_camt053_charges", "bank_charges", "posted", Seq(app(s7, s7.amount - 2500)))
    file("swift-mt103-20261215.fin") ++= s"""{1:F01HDFCINBBAXXX0000000000}{2:O1031200261215CHASUS33XXXX00000000002612151200N}{3:{121:8a562c67-ca16-48ba-b074-65581be6f108}}{4:
:20:GLOBEX-7781
:23B:CRED
:32A:261215USD${swiftMoney(s8.amount - 2500)}
:33B:USD${swiftMoney(s8.amount)}
:50K:/US123456789
GLOBEX INC
:52A:CHASUS33
:59:/50200099887766
ACME FOODS INDIA PVT LTD
:70:/INV/${s8.id}
:71A:SHA
:71F:USD25,00
-}
"""
    g("8a562c67-ca16-48ba-b074-65581be6f108", "swift_mt103_charges", "bank_charges", "posted", Seq(app(s8, s8.amount - 2500)))
    // open invoices nothing pays, so matching has something to get wrong
    for cu <- inCustomers if cu.country == "IN" do inv(cu, randomLines(1, 50, 200))
    (invs.toList, f.map((k, v) => k -> v.toString).toMap, gold.toList)

  // ---------- custom invoice template for acme-in (acme-us keeps the default) ----------
  val acmeInTemplate: String =
    """{%- set c = doc.input.currency -%}
<!DOCTYPE html><html lang="en"><head><meta charset="utf-8"><title>{{ doc.input.invoice_no }} · {{ tenant.name }}</title>
<style>body{font-family:Georgia,serif;margin:28px;color:#222} .band{background:{{ tenant.brand_color }};color:#fff;padding:14px 18px}
table{width:100%;border-collapse:collapse;margin-top:14px} th,td{border:1px solid #ccc;padding:5px 7px;font-size:12px} td.n{text-align:right}</style></head><body>
<div class="band"><strong>{{ tenant.name }}</strong> · GSTIN {{ doc.input.seller.gstin }} · {% if doc.tax_regime == "export" %}EXPORT INVOICE (LUT, without payment of IGST){% else %}TAX INVOICE{% endif %}</div>
<p>{{ doc.input.invoice_no }} dated {{ doc.input.invoice_date }} · due {{ doc.input.due_date }}<br>Bill to: <strong>{{ doc.input.buyer.legal_name }}</strong>{% if doc.input.buyer.gstin %} (GSTIN {{ doc.input.buyer.gstin }}){% endif %}, {{ doc.input.buyer.city }}</p>
<table><tr><th>Item</th><th>HSN</th><th>Qty</th><th>Rate</th><th>Taxable</th><th>Tax</th><th>Total</th></tr>
{% for l in doc.lines %}<tr><td>{{ l.description }}</td><td>{{ l.hsn }}</td><td class="n">{{ l.quantity }} {{ l.unit }}</td><td class="n">{{ l.unit_price_cents | money(c) }}</td>
<td class="n">{{ l.taxable_cents | money(c) }}</td><td class="n">{{ l.tax_cents | money(c) }} ({{ l.tax_rate_bps | pct }}%)</td><td class="n">{{ l.total_cents | money(c) }}</td></tr>{% endfor %}
<tr><td colspan="6"><strong>Total {{ c }}</strong> · {{ doc.amount_in_words }}</td><td class="n"><strong>{{ doc.total_cents | money(c) }}</strong></td></tr></table>
{% if doc.upi_uri %}<p>Pay instantly by UPI:</p>{{ doc.upi_uri | qr }}{% endif %}
<p style="font-size:11px">{{ tenant.terms }}{% if tenant.bank is defined %} · {{ tenant.bank.name }} A/c {{ tenant.bank.account }} IFSC {{ tenant.bank.ifsc }}{% endif %}</p>
</body></html>
"""

  // ---------- AP data for acme-in ----------
  final case class Vendor(id: String, name: String, country: String, ccy: String, account: Option[String], bankId: Option[String], vpa: Option[String],
                          section: Option[String], rate: Int, verified: Boolean)
  final case class Bill(id: String, vendor: String, no: String, due: LocalDate, ccy: String, taxable: Long, gross: Long, status: String = "approved")
  val vendors = List(
    Vendor("V-PKG", "Sunrise Packaging Pvt Ltd", "IN", "INR", Some("000111222333"), Some("ICIC0000456"), None, Some("194C"), 200, true),
    Vendor("V-LAW", "Mehta & Associates", "IN", "INR", Some("50100987654321"), Some("HDFC0000789"), None, Some("194J"), 1000, true),
    Vendor("V-TRN", "FastMove Logistics", "IN", "INR", Some("920020044556677"), Some("UTIB0001234"), None, Some("194C"), 100, true),
    Vendor("V-UPI", "Ravi Kumar Design", "IN", "INR", None, None, Some("ravi.design@okaxis"), None, 0, true),
    Vendor("V-EU", "Müller Verpackung GmbH", "DE", "EUR", Some("DE89370400440532013000"), Some("COBADEFFXXX"), None, None, 0, true),
    Vendor("V-FRD", "Swift Supplies Co", "IN", "INR", Some("123456789012"), Some("SBIN0004321"), None, Some("194C"), 200, false),
    Vendor("V-HLD", "Bright Ads", "IN", "INR", Some("777788889999"), Some("KKBK0000111"), None, Some("194C"), 200, true))
  val bills = List(
    Bill("B-1001", "V-PKG", "SP/26/881", LocalDate.of(2026, 12, 15), "INR", 1_000_000_00L, 1_180_000_00L),
    Bill("B-1002", "V-PKG", "SP/26/902", LocalDate.of(2026, 12, 18), "INR", 250_000_00L, 295_000_00L),
    Bill("B-1003", "V-LAW", "ML-2026-118", LocalDate.of(2026, 12, 10), "INR", 100_000_00L, 118_000_00L),
    Bill("B-1004", "V-TRN", "FM/7781", LocalDate.of(2026, 12, 17), "INR", 50_000_00L, 52_500_00L),
    Bill("B-1005", "V-UPI", "RK-12", LocalDate.of(2026, 12, 16), "INR", 25_000_00L, 25_000_00L),
    Bill("B-1006", "V-EU", "MV-2026-55", LocalDate.of(2026, 12, 14), "EUR", 5_000_00L, 5_000_00L),
    Bill("B-1007", "V-FRD", "SS-404", LocalDate.of(2026, 12, 12), "INR", 75_000_00L, 88_500_00L),
    Bill("B-1008", "V-HLD", "BA-9", LocalDate.of(2026, 12, 11), "INR", 40_000_00L, 47_200_00L, status = "on_hold"),
    Bill("B-1009", "V-PKG", "SP/26/950", LocalDate.of(2027, 1, 15), "INR", 300_000_00L, 354_000_00L))

  def goldAp: ujson.Obj =
    def net(b: Bill, v: Vendor) = b.gross - (if v.rate > 0 then tds(b.taxable, v.rate) else 0)
    val vm = vendors.map(v => v.id -> v).toMap
    val due = bills.filter(b => !b.due.isAfter(LocalDate.of(2026, 12, 18)))
    val payable = due.filter(b => b.status == "approved" && vm(b.vendor).verified)
    ujson.Obj(
      "as_of" -> "2026-12-18",
      "payments" -> ujson.Arr.from(payable.groupBy(_.vendor).toList.sortBy(_._1).map { (vid, bs) =>
        val v = vm(vid); val amount = bs.map(net(_, v)).sum
        ujson.Obj("vendor_id" -> vid, "currency" -> v.ccy, "amount_cents" -> amount,
          "tds_cents" -> bs.map(b => b.gross - net(b, v)).sum,
          "rail" -> (if v.ccy != "INR" then "SWIFT" else if v.account.isEmpty then "UPI" else if amount >= 20_000_000L then "RTGS" else "NEFT"),
          "final_status" -> (if v.name.contains("FastMove") then "rejected" else "settled"))
      }),
      "excluded" -> ujson.Arr.from(due.filterNot(payable.contains).map(_.id)))

  // ---------- write everything ----------
  /** Seeds the demo tenants. Runs on every `docker compose up`, so it leaves a database that already has tenants alone
    * (onboarded companies, synthetic tenants, approvals); `seed reset` wipes everything and seeds again. */
  def main(reset: Boolean = false): Unit =
    val existing = Db.use(db => Db.rows(db, "SELECT count(*) FROM tenants")(_.getInt(1))).headOption.getOrElse(0)
    if existing > 0 && !reset then
      println(s"already seeded: $existing tenant(s) in the database; nothing changed. `seed reset` wipes all data and seeds again.")
      return
    Schema.migrate()
    PaymentRequests.migrate()
    if reset then Audit.log(null, "system:seed", "seed.reset", "all tenants", ujson.Obj("note" -> "every tenant's data wiped and the demo tenants seeded again; the audit trail is kept"))
    val data = Path.of(Config.dataDir)
    for t <- List("acme-us", "acme-in") do
      val dir = data.resolve("inbox").resolve(t)
      Files.createDirectories(dir)
      Option(dir.toFile.listFiles()).foreach(_.foreach(_.delete()))
    for sub <- List("outbox", "bank-responses") do
      val root = data.resolve(sub).toFile
      def rm(f: java.io.File): Unit = { Option(f.listFiles()).foreach(_.foreach(rm)); if f != root then f.delete() }
      if root.exists then rm(root)

    val (usInv, usPays, usGold) = buildUs()
    // two US invoices with lines, so the default template has something to render for acme-us
    val usDocs = List(
      Inv("INV-US-9001", "acme-us", "RTL-002", "USD", 0, 0, LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 31),
        List(Line("Granola bars 12ct", "", 1200, "CS", 1899L, 825), Line("Cold brew 6pk", "", 300, "CS", 2450L, 825))),
      Inv("INV-US-9002", "acme-us", "RTL-004", "USD", 0, 0, LocalDate.of(2026, 12, 2), LocalDate.of(2026, 12, 31),
        List(Line("Trail mix 24ct", "", 500, "CS", 3175L, 0)))
    ).map { i => val (t, tot) = totals(i.lines, "non_gst", roundOff = false); i.copy(amount = tot, taxable = t) }
    Files.writeString(data.resolve("inbox/acme-us/lockbox-20261215.bai"), bai2(usPays))
    usPays.foreach(p => p.edi.foreach(e => Files.writeString(data.resolve(s"inbox/acme-us/remit-${p.ref}.820"), e)))

    val (inInv, inFiles, inGold) = buildIn()
    inFiles.foreach((name, body) => Files.writeString(data.resolve(s"inbox/acme-in/$name"), body))

    val gold = (usGold ++ inGold).map(g => ujson.Obj("tenant" -> g.tenant, "bank_ref" -> g.ref, "scenario" -> g.scenario,
      "exception_type" -> g.exception, "disposition" -> g.disposition, "applications" -> ujson.Arr.from(g.apps)))
    Files.writeString(data.resolve("gold.json"), ujson.write(ujson.Obj("cases" -> ujson.Arr.from(gold)), indent = 2))
    Files.writeString(data.resolve("gold_ap.json"), ujson.write(goldAp, indent = 2))

    Db.use { db =>
      db.setAutoCommit(false)
      Db.exec(db, "TRUNCATE synth_labels, risk_scores, orders, run_trace, approvals, cases, events, tds_payable, payment_lines, payments, payment_runs, bills, vendors, " +
        "document_templates, bank_charges, tds_receivable, deductions, applications, postings, invoice_lines, invoices, payer_ids, customers, tenant_bank_accounts, tenants, " +
        "tenant_settings, intake_channels, intake_messages, detected_payments, payment_keys, " +
        "payment_requests, processor_payments, processor_settlements, route_clearances CASCADE") // never audit_log
      Db.exec(db, "INSERT INTO tenants(tenant_id, name, country, base_currency, address_line1, city, pin, state_code, invoice_terms) VALUES (?,?,?,?,?,?,?,?,?)",
        "acme-us", "Acme Foods Inc", "US", "USD", "200 Market St", "Chicago", "60601", None, "Net 30. Remit by ACH to the account below.")
      Db.exec(db, "INSERT INTO tenants(tenant_id, name, country, base_currency, gstin, pan, address_line1, city, pin, state_code, upi_vpa, brand_color, invoice_terms) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
        "acme-in", "Acme Foods India Pvt Ltd", "IN", "INR", "27AAACA1234F1Z5", "AAACA1234F", "Plot 7, MIDC Bhosari", "Pune", "411026", "27",
        "acmefoods@hdfcbank", "#7a1f1f", "Payment due in 30 days. Quote the invoice number in your NEFT/RTGS/UPI remarks.")
      for (t, id, bank, acct, bid, ccy, ch, fmt, dflt) <- List(
          ("acme-us", "chase-operating", "JPMorgan Chase", "000123456789", "CHASUS33", "USD", "h2h_sftp", "pain.001", true),
          ("acme-in", "hdfc-current", "HDFC Bank", "50200012345678", "HDFC0000001", "INR", "h2h_sftp", "pain.001", true),
          ("acme-in", "hdfc-eefc-usd", "HDFC Bank", "50200099887766", "HDFCINBBXXX", "USD", "swift_service_bureau", "pain.001", false)) do
        Db.exec(db, "INSERT INTO tenant_bank_accounts(tenant_id, account_id, bank_name, account_no, bank_id, currency, channel, payment_format, is_default_for_payments) VALUES (?,?,?,?,?,?,?,?,?)",
          t, id, bank, acct, bid, ccy, ch, fmt, dflt)
      for (id, name) <- usCustomers do
        Db.exec(db, "INSERT INTO customers(customer_id, tenant_id, name, country, city) VALUES (?,?,?,?,?)", id, "acme-us", name, "US", "")
      for cu <- inCustomers do
        Db.exec(db, "INSERT INTO customers(customer_id, tenant_id, name, gstin, city, pin, state_code, country, tds_rates_bps, address_line1) VALUES (?,?,?,?,?,?,?,?,?,?)",
          cu.id, "acme-in", cu.name, cu.gstin, cu.city, cu.pin, cu.state, cu.country, cu.tds, "")
        for (kind, v) <- cu.payerIds do Db.exec(db, "INSERT INTO payer_ids VALUES (?,?,?,?)", "acme-in", kind, v, cu.id)
      for i <- usInv ++ usDocs ++ inInv do
        Db.exec(db, "INSERT INTO invoices(invoice_id, tenant_id, customer_id, currency, amount_cents, taxable_cents, open_cents, invoice_date, due_date) VALUES (?,?,?,?,?,?,?,?,?)", i.id, i.tenant, i.customer, i.currency, i.amount, i.taxable, i.amount, i.date, i.due)
        for (l, k) <- i.lines.zipWithIndex do
          Db.exec(db, "INSERT INTO invoice_lines VALUES (?,?,?,?,?,?,?,?,?)", i.id, k + 1, l.desc, l.hsn, l.qty.toString, l.unit, l.price, 0L, l.rateBps)
      Db.exec(db, "INSERT INTO document_templates(tenant_id, doc_type, version, body, active, created_by) VALUES (?,?,?,?,true,?)",
        "acme-in", "invoice", 1, acmeInTemplate, "seed")
      for v <- vendors do
        Db.exec(db, "INSERT INTO vendors(vendor_id, tenant_id, name, country, currency, account_no, bank_id, vpa, tds_section, tds_rate_bps, bank_verified) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
          v.id, "acme-in", v.name, v.country, v.ccy, v.account, v.bankId, v.vpa, v.section, v.rate, v.verified)
      for b <- bills do
        Db.exec(db, "INSERT INTO bills(bill_id, tenant_id, vendor_id, vendor_bill_no, bill_date, due_date, currency, gross_cents, taxable_cents, open_cents, status) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
          b.id, "acme-in", b.vendor, b.no, b.due.minusDays(30), b.due, b.ccy, b.gross, b.taxable, b.gross, b.status)
      // credit limits and a few new orders waiting for a credit decision (next-order risk)
      for (c, limit) <- List("KIR-001" -> 40_00_000_00L, "SHR-002" -> 5_00_000_00L) do
        Db.exec(db, "UPDATE customers SET credit_limit_cents=?, segment=? WHERE customer_id=?", limit, if c == "KIR-001" then "modern_trade" else "distributor", c)
      for (id, t, c, ccy, amt) <- List(
          ("SO-IN-9001", "acme-in", "KIR-001", "INR", 6_50_000_00L),
          ("SO-IN-9002", "acme-in", "SHR-002", "INR", 4_75_000_00L),
          ("SO-US-9001", "acme-us", usCustomers.head._1, "USD", 120_000_00L)) do
        Db.exec(db, "INSERT INTO orders(order_id, tenant_id, customer_id, order_date, currency, amount_cents) VALUES (?,?,?,current_date,?,?)", id, t, c, ccy, amt)
      Intake.demoChannels(db)
      db.commit()
    }
    // the demo bank files are a starting point for `cash run`; payment detection reacts to what arrives after them
    List("acme-us", "acme-in").foreach(Intake.baseline(_, "system:seed"))
    println(s"acme-us: ${usCustomers.size} customers, ${usInv.size + usDocs.size} invoices, ${usPays.size} payments (${usPays.count(_.edi.isDefined)} with remittances)")
    println(s"acme-in: ${inCustomers.size} customers, ${inInv.size} invoices, ${inGold.size} receipts in ${inFiles.size} bank files " +
      s"(${inFiles.keys.toList.sorted.mkString(", ")}); ${vendors.size} vendors, ${bills.size} bills")
    PaymentRequests.connectDemoProcessors()
