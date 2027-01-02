package i2c.agents

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.time.{Duration, LocalDate, LocalDateTime}
import java.time.format.DateTimeFormatter
import scala.util.Try

/** Bookkeeping connectors: the company's own books in TallyPrime or MCSCA (Mehta Computer Services, Surat).
  *
  * Two directions, both for receivables (AR) and payables (AP):
  *
  *  - sync      read the party ledgers (Sundry Debtors and Creditors) and the bills still outstanding from the books,
  *              keep them as a snapshot, and reconcile them with the open invoices and bills in i2c. Read only.
  *  - export    turn what i2c settled (AR receipts posted to invoices, AP payments the bank settled) into vouchers in
  *              the books: Tally receipt and payment vouchers with bill-wise allocation, through Tally's XML gateway;
  *              for MCSCA, which has no import interface, a voucher CSV for the accountant to load. Each voucher is
  *              checked before it leaves: balanced, ledger present in the books, base currency, period not frozen.
  *              A voucher goes once (REMOTEID in Tally, a unique row here).
  *
  * Modes, like every connector: `sandbox` reads the books from files under DATA_DIR/sandbox/books/<tenant>/<id>/ (a
  * Tally XML export or MCSCA CSV export can be dropped there; when the folder is empty a sample is made from i2c with
  * planted differences per side) and writes vouchers to DATA_DIR/outbox/<tenant>/books/<id>/. `live` talks to
  * TallyPrime's HTTP XML server (default port 9000) or reads MCSCA's MySQL database with a read-only account.
  *
  * Amounts are in paise (cents). Positive party balances and bill amounts mean "owed to us" on the AR side and "owed by
  * us" on the AP side, whatever sign convention the books use. */
object Books:
  val kinds = Set("tally", "mcs")
  val sides = List("ar", "ap")
  /** Differences up to one rupee are rounding, not a mismatch. */
  val tolerance = 100L

  // ---------- model ----------
  final case class Party(side: String, key: String, name: String, gstin: Option[String], balance: Long)
  final case class Bill(side: String, party: String, ref: String, date: Option[LocalDate], due: Option[LocalDate], amount: Long, open: Long)
  final case class Snapshot(parties: List[Party], bills: List[Bill], note: String)

  /** An open item in i2c: an invoice (AR) or a vendor bill (AP). */
  final case class Own(side: String, partyId: String, partyName: String, gstin: Option[String], ref: String, open: Long, amount: Long,
                       date: Option[LocalDate], due: Option[LocalDate])
  final case class OwnParty(side: String, id: String, name: String, gstin: Option[String])

  // ---------- amounts, dates, names ----------
  def paise(s: String): Long =
    val t = s.trim
    if t.isEmpty then 0L else
      val dr = t.toLowerCase.endsWith("dr"); val cr = t.toLowerCase.endsWith("cr")
      val digits = t.replaceAll("[^0-9.\\-]", "")
      val v = Try(BigDecimal(digits)).getOrElse(throw ToolError("bad_amount", s"not an amount: $s"))
      val p = (v * 100).setScale(0, BigDecimal.RoundingMode.HALF_UP).toLong
      if dr then -math.abs(p) else if cr then math.abs(p) else p
  def rupees(p: Long): String = (BigDecimal(p) / 100).setScale(2).bigDecimal.toPlainString

  private val dateFormats = List("yyyyMMdd", "d-MMM-yyyy", "d-MMM-yy", "dd/MM/yyyy", "d/M/yyyy", "yyyy-MM-dd", "dd-MM-yyyy")
    .map(p => DateTimeFormatter.ofPattern(p, java.util.Locale.ENGLISH))
  def date(s: String): Option[LocalDate] =
    val t = s.trim
    if t.isEmpty then None else dateFormats.iterator.flatMap(f => Try(LocalDate.parse(t, f)).toOption).nextOption()

  def norm(s: String): String = s.toUpperCase.replaceAll("[^A-Z0-9]", "")
  private val suffixes = List("PRIVATELIMITED", "PVTLTD", "PRIVATE", "PVT", "LIMITED", "LTD", "LLP", "INC", "CORPORATION", "CORP", "COMPANY", "CO")
  def normName(s: String): String =
    var n = norm(s.replace("&", "AND"))
    var changed = true
    while changed do
      changed = false
      for x <- suffixes if n.endsWith(x) && n.length > x.length do { n = n.dropRight(x.length); changed = true }
      if n.startsWith("THE") && n.length > 3 then { n = n.drop(3); changed = true }
    n

  // ---------- reconciliation ----------
  final case class PartyRow(side: String, i2cId: Option[String], i2cName: Option[String], bookKey: Option[String], bookName: Option[String],
                            matchedBy: String, i2cOpen: Long, booksOpen: Long, booksBalance: Long, i2cBills: Int, booksBills: Int):
    def diff: Long = i2cOpen - booksBalance
    def status: String =
      if i2cId.isEmpty then "only_in_books" else if bookKey.isEmpty then "not_in_books"
      else if math.abs(diff) <= tolerance && math.abs(i2cOpen - booksOpen) <= tolerance then "matched" else "differs"
  final case class Mismatch(side: String, kind: String, party: String, ref: String, i2cOpen: Option[Long], booksOpen: Option[Long], note: String)
  final case class Recon(parties: List[PartyRow], mismatches: List[Mismatch], skippedForeign: Map[String, Int]):
    def total(side: String, f: PartyRow => Long): Long = parties.filter(_.side == side).map(f).sum
    def summary(side: String): ujson.Obj =
      val ps = parties.filter(_.side == side); val ms = mismatches.filter(_.side == side)
      ujson.Obj("i2cOpen" -> total(side, _.i2cOpen), "booksOpen" -> total(side, _.booksOpen), "booksBalance" -> total(side, _.booksBalance),
        "difference" -> (total(side, _.i2cOpen) - total(side, _.booksBalance)), "parties" -> ps.size,
        "partiesMatched" -> ps.count(_.status == "matched"), "mismatches" -> ms.size,
        "byKind" -> ujson.Obj.from(ms.groupBy(_.kind).toList.sortBy(_._1).map((k, v) => k -> ujson.Num(v.size))),
        "skippedForeign" -> skippedForeign.getOrElse(side, 0))

  /** Match i2c parties to book ledgers, in the order given: explicit map, then GSTIN, then name, then code. A ledger
    * goes to one party only; `used` holds the ledgers already taken and is updated. */
  def matchParties(people: List[OwnParty], books: List[Party], partyMap: Map[String, String],
                   used: scala.collection.mutable.Set[String]): List[(OwnParty, Option[Party], String)] =
    val byKey = books.map(p => p.key -> p).toMap
    val byName = books.groupBy(p => normName(p.name)).collect { case (k, List(p)) => k -> p }
    val byKeyNorm = books.groupBy(p => norm(p.key)).collect { case (k, List(p)) => k -> p }
    val byGstin = books.flatMap(p => p.gstin.filter(_.nonEmpty).map(g => g.toUpperCase -> p)).groupBy(_._1).collect { case (k, List((_, p))) => k -> p }
    people.map { p =>
      val explicit = partyMap.get(p.id).flatMap(v => byKey.get(v).orElse(byName.get(normName(v))))
      val (hit, how) = explicit.map(_ -> "map")
        .orElse(p.gstin.filter(_.nonEmpty).flatMap(g => byGstin.get(g.toUpperCase)).map(_ -> "gstin"))
        .orElse(byName.get(normName(p.name)).map(_ -> "name"))
        .orElse(byKeyNorm.get(norm(p.id)).map(_ -> "code"))
        .filterNot((b, _) => used(b.key)) match
          case Some((b, how)) => (Some(b), how)
          case None => (None, "none")
      hit.foreach(b => used += b.key)
      (p, hit, how)
    }

  /** The book ledger (key) of each party a voucher names. Parties with open items are matched first, exactly as
    * `reconcile` matches them; then parties with nothing open any more (a customer or vendor paid in full) are matched
    * to the ledgers left. Without the second pass a fully paid party has no ledger and its voucher names the i2c party. */
  def ledgerKeys(open: List[OwnParty], others: List[OwnParty], snap: Snapshot, partyMap: Map[String, String]): Map[(String, String), String] =
    sides.flatMap { side =>
      val books = snap.parties.filter(_.side == side)
      val used = scala.collection.mutable.Set.empty[String]
      val first = open.filter(_.side == side).distinctBy(_.id).sortBy(_.name)
      val seen = first.map(_.id).toSet
      val rest = others.filter(p => p.side == side && !seen(p.id)).distinctBy(_.id).sortBy(_.name)
      (matchParties(first, books, partyMap, used) ++ matchParties(rest, books, partyMap, used))
        .flatMap((p, hit, _) => hit.map(b => (side, p.id) -> b.key))
    }.toMap

  /** Match parties (explicit map, then GSTIN, then name), then bills within each matched pair by reference. */
  def reconcile(own: List[Own], ownParties: List[OwnParty], snap: Snapshot, partyMap: Map[String, String]): Recon =
    val rows = List.newBuilder[PartyRow]; val miss = List.newBuilder[Mismatch]
    for side <- sides do
      val books = snap.parties.filter(_.side == side)
      val bookBills = snap.bills.filter(_.side == side).groupBy(_.party)
      val mine = own.filter(_.side == side).groupBy(_.partyId)
      val people = ownParties.filter(_.side == side).filter(p => mine.contains(p.id))
      val used = scala.collection.mutable.Set.empty[String]
      for (p, hit, how) <- matchParties(people.sortBy(_.name), books, partyMap, used) do
        val items = mine(p.id)
        val bills = hit.map(b => bookBills.getOrElse(b.key, Nil)).getOrElse(Nil)
        rows += PartyRow(side, Some(p.id), Some(p.name), hit.map(_.key), hit.map(_.name), how, items.map(_.open).sum, bills.map(_.open).sum,
          hit.map(_.balance).getOrElse(0L), items.size, bills.count(_.open != 0))
        hit match
          case None =>
            miss += Mismatch(side, "party_not_in_books", p.name, "", Some(items.map(_.open).sum), None,
              s"${items.size} open ${if side == "ar" then "invoice" else "bill"}(s); no ledger with this GSTIN or name")
          case Some(b) =>
            val theirs = bills.groupBy(x => norm(x.ref)).map((k, v) => k -> v.head)
            val ours = items.groupBy(x => norm(x.ref)).map((k, v) => k -> v.head)
            for (k, o) <- ours.toList.sortBy(_._2.ref) do theirs.get(k) match
              case None => miss += Mismatch(side, "missing_in_books", b.name, o.ref, Some(o.open), None, "open in i2c, no bill with this reference in the books")
              case Some(t) if t.open == 0 => miss += Mismatch(side, "settled_in_books", b.name, o.ref, Some(o.open), Some(0), "the books show this bill as settled")
              case Some(t) if math.abs(t.open - o.open) > tolerance =>
                miss += Mismatch(side, "amount_differs", b.name, o.ref, Some(o.open), Some(t.open), s"difference ${rupees(o.open - t.open)}")
              case _ => ()
            for (k, t) <- theirs.toList.sortBy(_._2.ref) if t.open != 0 && !ours.contains(k) do
              miss += Mismatch(side, "missing_in_i2c", b.name, t.ref, None, Some(t.open), "outstanding in the books, not open in i2c")
      for b <- books.sortBy(_.name) if !used(b.key) do
        val bills = bookBills.getOrElse(b.key, Nil)
        if b.balance != 0 || bills.exists(_.open != 0) then
          rows += PartyRow(side, None, None, Some(b.key), Some(b.name), "none", 0, bills.map(_.open).sum, b.balance, 0, bills.count(_.open != 0))
          miss += Mismatch(side, "party_only_in_books", b.name, "", None, Some(b.balance), "ledger has a balance; no matching party with open items in i2c")
    Recon(rows.result(), miss.result(), Map.empty)

  // ---------- vouchers ----------
  final case class Alloc(ref: String, amount: Long, kind: String) // kind: Agst Ref | On Account | New Ref
  /** amount: positive is a debit, negative a credit. */
  final case class Line(role: String, ledger: String, amount: Long, allocs: List[Alloc] = Nil)
  final case class Voucher(side: String, sourceId: String, vtype: String, number: String, date: LocalDate, partyLedger: String, currency: String,
                           narration: String, lines: List[Line]):
    def amount: Long = lines.filter(_.amount > 0).map(_.amount).sum
    def balanced: Boolean = lines.map(_.amount).sum == 0
    /** One entry per ledger and side, as Tally expects. Debits and credits to the same ledger stay apart: a journal
      * that moves a party's money from On Account to an invoice debits and credits the one party ledger. */
    def merged: List[Line] = lines.groupBy(l => (l.ledger, l.amount < 0)).toList.map { case ((l, _), ls) => Line(ls.head.role, l, ls.map(_.amount).sum, ls.flatMap(_.allocs)) }
      .sortBy(l => (if l.amount < 0 then 0 else 1, l.ledger)).filter(_.amount != 0)

  /** Unapplied.reapply posts held cash to an invoice as payment reference `<held ref>~R<n>`. */
  private val reappliedRef = "^(.+)~R[0-9]+$".r
  def reappliedFrom(paymentRef: String): Option[String] = paymentRef match
    case reappliedRef(held) => Some(held)
    case _ => None

  /** Cash held on account, applied to invoices later. The bank had the money when it was first received (that receipt
    * credited it to the party On Account), so this is a Journal: the party is debited On Account and credited against
    * each invoice. No bank line, or the bank would count the same cash twice.
    * apps: (invoice, party ledger, applied, deduction). */
  def reapplyJournal(id: String, paymentRef: String, held: String, day: LocalDate, currency: String,
                     apps: List[(String, String, Long, Long)], deductionsLedger: String): Voucher =
    val lines = apps.flatMap { (inv, led, applied, ded) =>
      List(Line("party", led, applied, List(Alloc(held, applied, "On Account"))), Line("party", led, -(applied + ded), List(Alloc(inv, -(applied + ded), "Agst Ref")))) ++
        (if ded != 0 then List(Line("deductions", deductionsLedger, ded)) else Nil)
    }
    Voucher("ar", id, "Journal", id.take(40), day, apps.headOption.map(_._2).getOrElse(""), currency,
      s"i2c reapplied $held to ${apps.map(_._1).distinct.mkString(", ")} ($paymentRef)", lines)

  /** The first day whose receipts and payments become vouchers. There is no default: a first Send would otherwise turn
    * the whole posting history into vouchers, most of them booked in the books by hand already. ISO dates only. */
  def exportFrom(c: Connectors.Connector): LocalDate =
    val s = c.str("export_from").getOrElse(throw ToolError("connector_config",
      s"${c.id} needs export_from (yyyy-mm-dd): the first day whose receipts and payments go into the books"))
    Try(LocalDate.parse(s.trim)).getOrElse(throw ToolError("connector_config", s"${c.id}: export_from '$s' is not a date (yyyy-mm-dd)"))

  /** The Tally company to read and write. TallyPrime's XML server answers for whichever company is open on that PC when
    * the request names none, so live mode requires it: vouchers must never land in another company's books. */
  def tallyCompany(c: Connectors.Connector): Option[String] =
    val co = c.str("company")
    if c.mode == "live" && co.isEmpty then
      throw ToolError("connector_config", s"${c.id}: live Tally needs company, the company name exactly as Tally shows it")
    co

  val defaultLedgers = Map("bank" -> "Bank Account", "tds_receivable" -> "TDS Receivable", "tds_payable" -> "TDS Payable",
    "deductions" -> "Discount Allowed", "bank_charges" -> "Bank Charges")

  private def esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")
  private def tallyDate(d: LocalDate) = d.format(DateTimeFormatter.BASIC_ISO_DATE)

  object Tally:
    def exportRequest(id: String, tpe: String, fetch: String, company: Option[String]): String =
      val co = company.map(c => s"<SVCURRENTCOMPANY>${esc(c)}</SVCURRENTCOMPANY>").getOrElse("")
      s"""<ENVELOPE><HEADER><VERSION>1</VERSION><TALLYREQUEST>Export</TALLYREQUEST><TYPE>Collection</TYPE><ID>$id</ID></HEADER>
         |<BODY><DESC><STATICVARIABLES><SVEXPORTFORMAT>$$$$SysName:XML</SVEXPORTFORMAT>$co</STATICVARIABLES>
         |<TDL><TDLMESSAGE><COLLECTION NAME="$id" ISMODIFY="No"><TYPE>$tpe</TYPE><FETCH>$fetch</FETCH></COLLECTION></TDLMESSAGE></TDL>
         |</DESC></BODY></ENVELOPE>""".stripMargin
    val groupsRequest = (c: Option[String]) => exportRequest("I2CGroups", "Group", "Name, Parent", c)
    val ledgersRequest = (c: Option[String]) => exportRequest("I2CLedgers", "Ledger", "Name, Parent, ClosingBalance, PartyGSTIN", c)
    val billsRequest = (c: Option[String]) => exportRequest("I2CBills", "Bills", "Name, Parent, BillDate, BillDueDate, OpeningBalance, ClosingBalance", c)

    /** Tally writes control characters as numeric entities that XML 1.0 refuses; drop them before parsing. */
    def clean(xml: String): String =
      xml.replaceAll("&#(?:x0*[0-8bBcCeEfF]|x0*1[0-9a-fA-F]|0*(?:[0-8]|1[124-9]|2[0-9]|3[01]));", "").replace("\uFEFF", "")
    private def load(xml: String) =
      val f = javax.xml.parsers.SAXParserFactory.newInstance()
      f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
      f.setFeature("http://xml.org/sax/features/external-general-entities", false)
      scala.xml.XML.withSAXParser(f.newSAXParser()).loadString(clean(xml))
    private def name(n: scala.xml.Node): String =
      Option(n \@ "NAME").filter(_.nonEmpty).orElse((n \ "NAME").headOption.map(_.text)).orElse((n \ "NAME.LIST" \ "NAME").headOption.map(_.text)).getOrElse("").trim
    private def field(n: scala.xml.Node, f: String) = (n \ f).headOption.map(_.text.trim).getOrElse("")

    def parseGroups(xml: String): Map[String, String] = (load(xml) \\ "GROUP").map(g => name(g) -> field(g, "PARENT")).filter(_._1.nonEmpty).toMap
    final case class LedgerRow(name: String, parent: String, closing: Long, gstin: Option[String])
    def parseLedgers(xml: String): List[LedgerRow] = (load(xml) \\ "LEDGER").toList.map(l =>
      LedgerRow(name(l), field(l, "PARENT"), paise(field(l, "CLOSINGBALANCE")),
        Option(field(l, "PARTYGSTIN")).filter(_.nonEmpty).orElse((l \\ "GSTIN").headOption.map(_.text.trim).filter(_.nonEmpty)))).filter(_.name.nonEmpty)
    final case class BillRow(name: String, parent: String, date: Option[LocalDate], due: Option[LocalDate], opening: Long, closing: Long)
    def parseBills(xml: String): List[BillRow] = (load(xml) \\ "BILL").toList.map(b =>
      BillRow(name(b), field(b, "PARENT"), date(field(b, "BILLDATE")), date(field(b, "BILLDUEDATE")), paise(field(b, "OPENINGBALANCE")),
        paise(field(b, "CLOSINGBALANCE")))).filter(_.name.nonEmpty)

    /** Which side a group belongs to: walk up the parents to a configured primary group. */
    def sideOf(group: String, groups: Map[String, String], debtors: Set[String], creditors: Set[String]): Option[String] =
      var g = group; var steps = 0
      while g.nonEmpty && steps < 30 do
        if debtors.exists(_.equalsIgnoreCase(g)) then return Some("ar")
        if creditors.exists(_.equalsIgnoreCase(g)) then return Some("ap")
        g = groups.getOrElse(g, ""); steps += 1
      None

    /** Debit balances are negative in Tally: a debtor owes us -closing, we owe a creditor +closing. */
    def snapshot(groups: Map[String, String], ledgers: List[LedgerRow], bills: List[BillRow], debtors: Set[String], creditors: Set[String]): Snapshot =
      val side = ledgers.flatMap(l => sideOf(l.parent, groups, debtors, creditors).map(l.name -> _)).toMap
      def sign(s: String, v: Long) = if s == "ar" then -v else v
      val parties = ledgers.flatMap(l => side.get(l.name).map(s => Party(s, l.name, l.name, l.gstin, sign(s, l.closing))))
      val bs = bills.flatMap(b => side.get(b.parent).map(s => Bill(s, b.parent, b.name, b.date, b.due,
        if b.opening != 0 then sign(s, b.opening) else sign(s, b.closing), sign(s, b.closing))))
      Snapshot(parties, bs, s"${ledgers.size} ledgers, ${bills.size} bills read")

    def voucherXml(v: Voucher, tenant: String): String =
      val entries = v.merged.map { l =>
        val allocs = l.allocs.map(a => s"<BILLALLOCATIONS.LIST><NAME>${esc(a.ref)}</NAME><BILLTYPE>${a.kind}</BILLTYPE><AMOUNT>${rupees(-a.amount)}</AMOUNT></BILLALLOCATIONS.LIST>").mkString
        s"<ALLLEDGERENTRIES.LIST><LEDGERNAME>${esc(l.ledger)}</LEDGERNAME><ISDEEMEDPOSITIVE>${if l.amount > 0 then "Yes" else "No"}</ISDEEMEDPOSITIVE>" +
          s"<AMOUNT>${rupees(-l.amount)}</AMOUNT>$allocs</ALLLEDGERENTRIES.LIST>"
      }.mkString("\n  ")
      s"""<VOUCHER REMOTEID="${esc(remoteId(tenant, v))}" VCHTYPE="${v.vtype}" ACTION="Create" OBJVIEW="Accounting Voucher View">
         |  <DATE>${tallyDate(v.date)}</DATE><EFFECTIVEDATE>${tallyDate(v.date)}</EFFECTIVEDATE>
         |  <VOUCHERTYPENAME>${v.vtype}</VOUCHERTYPENAME><VOUCHERNUMBER>${esc(v.number)}</VOUCHERNUMBER>
         |  <PARTYLEDGERNAME>${esc(v.partyLedger)}</PARTYLEDGERNAME><NARRATION>${esc(v.narration)}</NARRATION>
         |  $entries
         |</VOUCHER>""".stripMargin
    def remoteId(tenant: String, v: Voucher) = s"i2c:$tenant:${v.side}:${v.sourceId}"
    def importEnvelope(vouchers: List[String], company: Option[String]): String =
      val co = company.map(c => s"<STATICVARIABLES><SVCURRENTCOMPANY>${esc(c)}</SVCURRENTCOMPANY></STATICVARIABLES>").getOrElse("")
      s"""<ENVELOPE><HEADER><TALLYREQUEST>Import Data</TALLYREQUEST></HEADER><BODY><IMPORTDATA>
         |<REQUESTDESC><REPORTNAME>Vouchers</REPORTNAME>$co</REQUESTDESC>
         |<REQUESTDATA><TALLYMESSAGE xmlns:UDF="TallyUDF">
         |${vouchers.mkString("\n")}
         |</TALLYMESSAGE></REQUESTDATA></IMPORTDATA></BODY></ENVELOPE>""".stripMargin

    final case class ImportResult(created: Int, altered: Int, errors: Int, messages: List[String])
    def parseImport(xml: String): ImportResult =
      val x = load(xml)
      def n(tag: String) = (x \\ tag).headOption.flatMap(_.text.trim.toIntOption).getOrElse(0)
      ImportResult(n("CREATED"), n("ALTERED"), n("ERRORS") + n("EXCEPTIONS"), (x \\ "LINEERROR").map(_.text.trim).filter(_.nonEmpty).toList)

  object Mcs:
    /** The CSV columns this connector reads from a file and the same rows it reads from MCSCA's MySQL tables. */
    val partiesHeader = "accd,acname,gstin,grpcd,side,clbal"
    val outstandingHeader = "side,bkcd,accd,vono,trdt,duedt,amnt,settled"
    def csvRow(cells: Seq[String]): String = cells.map(c => if c.exists(ch => ch == ',' || ch == '"' || ch == '\n') then "\"" + c.replace("\"", "\"\"") + "\"" else c).mkString(",")
    def parseCsv(text: String): List[Map[String, String]] =
      val lines = text.linesIterator.map(_.stripSuffix("\r")).filter(_.trim.nonEmpty).toList
      lines match
        case head :: rest =>
          val cols = split(head).map(_.trim.toLowerCase)
          rest.map(l => cols.zipAll(split(l), "", "").toMap)
        case Nil => Nil
    private def split(line: String): List[String] =
      val out = List.newBuilder[String]; val cur = StringBuilder(); var q = false; var i = 0
      while i < line.length do
        val c = line(i)
        if q then
          if c == '"' && i + 1 < line.length && line(i + 1) == '"' then { cur += '"'; i += 1 }
          else if c == '"' then q = false else cur += c
        else if c == '"' then q = true
        else if c == ',' then { out += cur.toString; cur.clear() }
        else cur += c
        i += 1
      out += cur.toString
      out.result()

    /** MCSCA keeps closing balances debit-positive: a debtor's balance is what it owes; a creditor's is negative. */
    def snapshot(parties: List[Map[String, String]], outstanding: List[Map[String, String]]): Snapshot =
      val ps = parties.flatMap { r =>
        val side = r.getOrElse("side", "").toLowerCase
        if !sides.contains(side) then None else
          val bal = paise(r.getOrElse("clbal", "0"))
          Some(Party(side, r("accd").trim, r.getOrElse("acname", r("accd")).trim, r.get("gstin").map(_.trim).filter(_.nonEmpty), if side == "ar" then bal else -bal))
      }
      val bs = outstanding.flatMap { r =>
        val side = r.getOrElse("side", "").toLowerCase
        if !sides.contains(side) then None else
          val amt = paise(r.getOrElse("amnt", "0")); val settled = paise(r.getOrElse("settled", "0"))
          Some(Bill(side, r("accd").trim, r("vono").trim, date(r.getOrElse("trdt", "")), date(r.getOrElse("duedt", "")), amt, amt - settled))
      }
      Snapshot(ps, bs, s"${parties.size} parties, ${outstanding.size} outstanding bills read")

    /** Live: MCSCA's own tables. mnpim holds accounts (comcd, coyr, accd, acname, grpcd, xstno = GSTIN, clbal);
      * mntra holds vouchers, and a bill is outstanding while amnt - (amntrp + amntrpad) is not zero, as in its
      * Outstanding report. Books (bkcd) say which vouchers are sales and purchases. */
    def read(c: Connectors.Connector): Snapshot =
      Class.forName("org.mariadb.jdbc.Driver")
      val url = s"jdbc:mariadb://${c.need("host")}:${c.str("port").getOrElse("3306")}/${c.need("database")}?connectTimeout=10000&socketTimeout=120000"
      val sales = list(c, "sales_books"); val purchases = list(c, "purchase_books")
      if sales.isEmpty && purchases.isEmpty then throw ToolError("connector_config", s"${c.id} needs sales_books or purchase_books (MCSCA book codes)")
      val debtorGroups = list(c, "debtor_groups"); val creditorGroups = list(c, "creditor_groups")
      val pw = c.str("password_secret").map(_ => c.secret("password_secret")).getOrElse("")
      scala.util.Using.resource(java.sql.DriverManager.getConnection(url, c.need("user"), pw)) { db =>
        db.setReadOnly(true)
        val co = c.need("company"); val yr = c.need("year")
        def q(sql: String, ps: Seq[String])(f: java.sql.ResultSet => Map[String, String]) =
          scala.util.Using.resource(db.prepareStatement(sql)) { p =>
            ps.zipWithIndex.foreach((v, i) => p.setString(i + 1, v))
            val rs = p.executeQuery(); Iterator.continually(rs).takeWhile(_.next()).map(f).toList
          }
        def in(xs: Seq[String]) = xs.map(_ => "?").mkString(",")
        val books = sales.map(_ -> "ar") ++ purchases.map(_ -> "ap")
        val bookSide = books.toMap
        val out = q(s"""SELECT bkcd, accd, vono, coalesce(voex,''), coalesce(trdt,''), coalesce(duedt,''), amnt, coalesce(amntrp,0)+coalesce(amntrpad,0)
                       FROM mntra WHERE cocd=? AND coyr=? AND bkcd IN (${in(books.map(_._1))}) AND amnt-(coalesce(amntrp,0)+coalesce(amntrpad,0)) <> 0""",
          Seq(co, yr) ++ books.map(_._1))(r => Map("side" -> bookSide.getOrElse(r.getString(1).trim, ""), "bkcd" -> r.getString(1), "accd" -> r.getString(2),
          "vono" -> (r.getString(3).trim + r.getString(4).trim), "trdt" -> r.getString(5), "duedt" -> r.getString(6),
          "amnt" -> r.getBigDecimal(7).toPlainString, "settled" -> r.getBigDecimal(8).toPlainString))
        val sideOfAccount = out.groupBy(_("accd").trim).map((a, rs) => a -> rs.head("side"))
        val groupSide = debtorGroups.map(_ -> "ar").toMap ++ creditorGroups.map(_ -> "ap").toMap
        val accountFilter = if groupSide.nonEmpty then s" AND grpcd IN (${in(groupSide.keys.toSeq)})" else ""
        val parties = q(s"SELECT accd, acname, coalesce(xstno,''), coalesce(grpcd,''), coalesce(clbal,0) FROM mnpim WHERE comcd=? AND coyr=? AND accd<>comcd$accountFilter",
          Seq(co, yr) ++ groupSide.keys.toSeq)(r => Map("accd" -> r.getString(1).trim, "acname" -> r.getString(2), "gstin" -> r.getString(3), "grpcd" -> r.getString(4),
            "clbal" -> r.getBigDecimal(5).toPlainString))
          .map(p => p + ("side" -> groupSide.getOrElse(p("grpcd").trim, sideOfAccount.getOrElse(p("accd"), ""))))
        snapshot(parties.filter(_("side").nonEmpty), out)
      }
    private def list(c: Connectors.Connector, k: String): List[String] = c.config.value.get(k) match
      case Some(ujson.Arr(xs)) => xs.toList.flatMap(_.strOpt).map(_.trim).filter(_.nonEmpty)
      case Some(ujson.Str(s)) => s.split(",").map(_.trim).filter(_.nonEmpty).toList
      case _ => Nil

    /** MCSCA has no voucher import: a CSV in its own field names, one row per ledger line, for the accountant. */
    val voucherHeader = "cocd,coyr,bkcd,trdt,vono,crdr,accd,acname,amnt,refr,narration"
    def voucherRows(v: Voucher, company: String, year: String, book: String, codes: Map[String, String]): List[String] =
      v.lines.filter(_.amount != 0).flatMap { l =>
        val refs = if l.allocs.isEmpty then List(Alloc("", l.amount, "")) else l.allocs
        refs.map(a => csvRow(Seq(company, year, book, v.date.format(DateTimeFormatter.ofPattern("dd/MM/yyyy")), v.number, if a.amount > 0 then "D" else "C",
          codes.getOrElse(l.ledger, l.ledger), l.ledger, rupees(math.abs(a.amount)), a.ref, v.narration)))
      }

  // ---------- storage ----------
  private def q[T](sql: String, ps: Any*)(f: java.sql.ResultSet => T): List[T] = Db.use(db => Db.rows(db, sql, ps*)(f))
  private def exec(sql: String, ps: Any*): Int = Db.use(db => Db.exec(db, sql, ps*))

  def store(tenant: String, id: String, s: Snapshot): Unit =
    Db.use { db =>
      db.setAutoCommit(false)
      try
        Db.exec(db, "DELETE FROM book_parties WHERE tenant_id=? AND connector_id=?", tenant, id)
        Db.exec(db, "DELETE FROM book_bills WHERE tenant_id=? AND connector_id=?", tenant, id)
        val pp = db.prepareStatement("INSERT INTO book_parties(tenant_id, connector_id, side, party_key, name, gstin, balance_cents) VALUES (?,?,?,?,?,?,?) ON CONFLICT DO NOTHING")
        for p <- s.parties do
          pp.setString(1, tenant); pp.setString(2, id); pp.setString(3, p.side); pp.setString(4, p.key); pp.setString(5, p.name)
          pp.setString(6, p.gstin.orNull); pp.setLong(7, p.balance); pp.addBatch()
        pp.executeBatch(); pp.close()
        val bp = db.prepareStatement("""INSERT INTO book_bills(tenant_id, connector_id, side, party_key, bill_ref, bill_date, due_date, amount_cents, open_cents)
          VALUES (?,?,?,?,?,?,?,?,?) ON CONFLICT (tenant_id, connector_id, side, party_key, bill_ref) DO UPDATE SET open_cents = book_bills.open_cents + EXCLUDED.open_cents,
          amount_cents = book_bills.amount_cents + EXCLUDED.amount_cents""")
        for b <- s.bills do
          bp.setString(1, tenant); bp.setString(2, id); bp.setString(3, b.side); bp.setString(4, b.party); bp.setString(5, b.ref)
          bp.setObject(6, b.date.orNull); bp.setObject(7, b.due.orNull); bp.setLong(8, b.amount); bp.setLong(9, b.open); bp.addBatch()
        bp.executeBatch(); bp.close()
        db.commit()
      catch
        case e: Throwable =>
          db.rollback(); throw e
      finally db.setAutoCommit(true)
    }

  def stored(tenant: String, id: String): Snapshot =
    Snapshot(
      q("SELECT side, party_key, name, gstin, balance_cents FROM book_parties WHERE tenant_id=? AND connector_id=?", tenant, id)(r =>
        Party(r.getString(1), r.getString(2), r.getString(3), Option(r.getString(4)), r.getLong(5))),
      q("SELECT side, party_key, bill_ref, bill_date, due_date, amount_cents, open_cents FROM book_bills WHERE tenant_id=? AND connector_id=?", tenant, id)(r =>
        Bill(r.getString(1), r.getString(2), r.getString(3), Option(r.getDate(4)).map(_.toLocalDate), Option(r.getDate(5)).map(_.toLocalDate), r.getLong(6), r.getLong(7))),
      "stored")

  private def baseCurrency(tenant: String): String =
    q("SELECT base_currency FROM tenants WHERE tenant_id=?", tenant)(_.getString(1)).headOption.getOrElse(throw ToolError("unknown_tenant", tenant))

  /** What i2c has open, in the base currency (other currencies are counted, not compared: books hold them in base). */
  def own(tenant: String, modules: Set[String]): (List[Own], List[OwnParty], Map[String, Int]) =
    val base = baseCurrency(tenant)
    val ar = if !modules("ar") then Nil else
      q("""SELECT i.customer_id, c.name, c.gstin, i.invoice_id, i.open_cents, i.amount_cents, i.invoice_date, i.due_date, i.currency
           FROM invoices i JOIN customers c USING (customer_id) WHERE i.tenant_id=? AND i.open_cents > 0""", tenant)(r =>
        (Own("ar", r.getString(1), r.getString(2), Option(r.getString(3)), r.getString(4), r.getLong(5), r.getLong(6),
          Option(r.getDate(7)).map(_.toLocalDate), Option(r.getDate(8)).map(_.toLocalDate)), r.getString(9)))
    val ap = if !modules("ap") then Nil else
      q("""SELECT b.vendor_id, v.name, v.gstin, b.vendor_bill_no, b.open_cents, b.gross_cents, b.bill_date, b.due_date, b.currency
           FROM bills b JOIN vendors v USING (vendor_id) WHERE b.tenant_id=? AND b.open_cents > 0""", tenant)(r =>
        (Own("ap", r.getString(1), r.getString(2), Option(r.getString(3)), r.getString(4), r.getLong(5), r.getLong(6),
          Option(r.getDate(7)).map(_.toLocalDate), Option(r.getDate(8)).map(_.toLocalDate)), r.getString(9)))
    val all = ar ++ ap
    val (same, other) = all.partition(_._2 == base)
    val items = same.map(_._1)
    val parties = items.map(o => OwnParty(o.side, o.partyId, o.partyName, o.gstin)).distinct
    (items, parties, other.groupBy(_._1.side).map((k, v) => k -> v.size))

  // ---------- sync ----------
  private def dir(parts: String*): Path = { val p = Path.of(Config.dataDir, parts*); Files.createDirectories(p); p }
  def sandboxDir(c: Connectors.Connector): Path = dir("sandbox", "books", c.tenant, c.id)
  private def http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
  private def listCfg(c: Connectors.Connector, k: String, default: List[String]): List[String] = c.config.value.get(k) match
    case Some(ujson.Arr(xs)) => xs.toList.flatMap(_.strOpt)
    case Some(ujson.Str(s)) => s.split(",").map(_.trim).filter(_.nonEmpty).toList
    case _ => default

  def tallyPost(c: Connectors.Connector, body: String): String =
    val url = c.str("url").getOrElse("http://localhost:9000")
    val u = Try(URI.create(url)).getOrElse(throw ToolError("connector_config", s"${c.id}: url is not a URL"))
    if !Set("http", "https")(u.getScheme) then throw ToolError("connector_config", s"${c.id}: url must be http(s)")
    val r = http.send(HttpRequest.newBuilder(u).timeout(Duration.ofSeconds(c.str("timeout_seconds").flatMap(_.toIntOption).getOrElse(60)))
      .header("Content-Type", "text/xml; charset=utf-8").POST(HttpRequest.BodyPublishers.ofString(body, UTF_8)).build(), HttpResponse.BodyHandlers.ofByteArray())
    if r.statusCode() / 100 != 2 then throw ToolError("tally_refused", s"Tally answered HTTP ${r.statusCode()}")
    val bytes = r.body()
    // TallyPrime answers in UTF-16 when asked in it; detect the byte-order mark
    if bytes.length >= 2 && ((bytes(0) == 0xFF.toByte && bytes(1) == 0xFE.toByte) || (bytes(0) == 0xFE.toByte && bytes(1) == 0xFF.toByte)) then
      new String(bytes, java.nio.charset.StandardCharsets.UTF_16) else new String(bytes, UTF_8)

  private def readTally(c: Connectors.Connector): Snapshot =
    val company = tallyCompany(c)
    val debtors = listCfg(c, "debtor_groups", List("Sundry Debtors")).toSet
    val creditors = listCfg(c, "creditor_groups", List("Sundry Creditors")).toSet
    val (g, l, b) =
      if c.mode == "live" then (tallyPost(c, Tally.groupsRequest(company)), tallyPost(c, Tally.ledgersRequest(company)), tallyPost(c, Tally.billsRequest(company)))
      else
        val d = sandboxDir(c)
        if !Files.exists(d.resolve("ledgers.xml")) then Sample.write(c)
        def rd(n: String) = if Files.exists(d.resolve(n)) then Files.readString(d.resolve(n), UTF_8) else "<ENVELOPE/>"
        (rd("groups.xml"), rd("ledgers.xml"), rd("bills.xml"))
    Tally.snapshot(Tally.parseGroups(g), Tally.parseLedgers(l), Tally.parseBills(b), debtors, creditors)

  private def readMcs(c: Connectors.Connector): Snapshot =
    if c.mode == "live" then Mcs.read(c)
    else
      val d = sandboxDir(c)
      if !Files.exists(d.resolve("parties.csv")) then Sample.write(c)
      def rd(n: String) = if Files.exists(d.resolve(n)) then Files.readString(d.resolve(n), UTF_8) else ""
      Mcs.snapshot(Mcs.parseCsv(rd("parties.csv")), Mcs.parseCsv(rd("outstanding.csv")))

  /** Read the books, keep the snapshot, reconcile. Returns a one-line result (the connector framework records it). */
  def sync(c: Connectors.Connector, by: String, modules: Set[String] = Subscriptions.active()): String =
    Platform.migrate()
    val started = java.time.OffsetDateTime.now().toString
    val result = Try {
      val s = c.kind match
        case "tally" => readTally(c)
        case "mcs" => readMcs(c)
        case k => throw ToolError("bad_kind", s"$k is not a bookkeeping connector")
      store(c.tenant, c.id, s)
      val r = reconcileNow(c, modules)
      (s, r)
    }
    result match
      case scala.util.Success((s, r)) =>
        val ar = r.summary("ar"); val ap = r.summary("ap")
        val text = s"${c.mode}: ${s.note}; AR difference ${rupees(ar("difference").num.toLong)}, AP difference ${rupees(ap("difference").num.toLong)}, " +
          s"${r.mismatches.size} item(s) to review"
        exec("""INSERT INTO book_syncs(tenant_id, connector_id, kind, mode, started_at, status, parties, bills, ar_difference_cents, ap_difference_cents, mismatches, detail, by_actor)
                VALUES (?,?,?,?,?::timestamptz,'ok',?,?,?,?,?,?,?)""", c.tenant, c.id, c.kind, c.mode, started, s.parties.size, s.bills.size,
          ar("difference").num.toLong, ap("difference").num.toLong, r.mismatches.size, text, by)
        Audit.log(c.tenant, by, "books.synced", c.id, ujson.Obj("kind" -> c.kind, "mode" -> c.mode, "parties" -> s.parties.size, "bills" -> s.bills.size,
          "mismatches" -> r.mismatches.size))
        text
      case scala.util.Failure(e) =>
        val msg = Option(e.getMessage).getOrElse(e.getClass.getSimpleName)
        exec("""INSERT INTO book_syncs(tenant_id, connector_id, kind, mode, started_at, status, detail, by_actor) VALUES (?,?,?,?,?::timestamptz,'failed',?,?)""",
          c.tenant, c.id, c.kind, c.mode, started, msg.take(500), by)
        throw e

  def partyMap(c: Connectors.Connector): Map[String, String] =
    c.config.value.get("party_map").collect { case o: ujson.Obj => o.value.toMap.collect { case (k, ujson.Str(v)) => k -> v } }.getOrElse(Map.empty)

  def reconcileNow(c: Connectors.Connector, modules: Set[String]): Recon =
    val (items, parties, foreign) = own(c.tenant, modules)
    val snap = stored(c.tenant, c.id)
    val keep = snap.copy(parties = snap.parties.filter(p => modules(p.side)), bills = snap.bills.filter(b => modules(b.side)))
    reconcile(items, parties, keep, partyMap(c)).copy(skippedForeign = foreign)

  // ---------- export ----------
  final case class Planned(v: Voucher, problems: List[String])

  /** Vouchers not yet sent to these books: AR postings and AP payments the bank settled, from `export_from` on. */
  def pending(c: Connectors.Connector, modules: Set[String]): List[Planned] =
    Platform.migrate()
    val tenant = c.tenant
    val base = baseCurrency(tenant)
    val from = exportFrom(c)
    val ledgers: Map[String, String] = defaultLedgers ++ c.config.value.get("ledgers").collect { case o: ujson.Obj => o.value.collect { case (k, ujson.Str(v)) => k -> v }.toMap }
      .getOrElse(Map.empty[String, String])
    val snap = stored(tenant, c.id)
    val keep = snap.copy(parties = snap.parties.filter(p => modules(p.side)), bills = snap.bills.filter(b => modules(b.side)))
    // MCSCA vouchers carry the account code (accd); Tally vouchers the ledger name
    val known = if c.kind == "tally" then snap.parties.map(_.key).toSet ++ snap.parties.map(_.name).toSet else snap.parties.map(_.key).toSet
    val map = partyMap(c)
    val sent = q("SELECT side || ':' || source_id FROM book_vouchers WHERE tenant_id=? AND connector_id=? AND status IN ('sent','file')", tenant, c.id)(_.getString(1)).toSet
    val frozen = Policy.frozen(Policy.get(tenant))
    def check(v: Voucher, parties: List[String]): Planned =
      val p = List.newBuilder[String]
      if !v.balanced then p += s"does not balance (off by ${rupees(v.lines.map(_.amount).sum)})"
      if v.currency != base then p += s"${v.currency} receipt: post foreign-currency vouchers by hand"
      if frozen then p += "the period is frozen"
      if snap.parties.nonEmpty then
        for l <- parties.distinct if l.nonEmpty && !known(l) do p += s"no ledger '$l' in the books"
      if snap.parties.isEmpty then p += "sync the books first"
      if v.partyLedger.isEmpty then p += "no party on this voucher"
      Planned(v, p.result())

    // (invoice, customer id, customer name, customer GSTIN, applied, deduction)
    type App = (String, String, String, Option[String], Long, Long)
    val posts: List[((String, String, String, Long, LocalDate), List[App])] = if !modules("ar") then Nil else
      q("SELECT posting_id, payment_ref, currency, total_cents, created_at::date FROM postings WHERE tenant_id=? AND created_at::date >= ? ORDER BY created_at, posting_id",
        tenant, from)(r => (r.getString(1), r.getString(2), r.getString(3), r.getLong(4), r.getDate(5).toLocalDate)).filterNot(p => sent(s"ar:${p._1}"))
        .map(p => p -> q("""SELECT a.invoice_id, i.customer_id, c.name, c.gstin, a.applied_cents, a.deduction_cents FROM applications a JOIN invoices i USING (invoice_id)
                            JOIN customers c ON c.customer_id = i.customer_id WHERE a.posting_id=? ORDER BY a.id""", p._1)(r =>
          (r.getString(1), r.getString(2), r.getString(3), Option(r.getString(4)), r.getLong(5), r.getLong(6))))
    // (bill no, gross, tds, other deductions, paid)
    type PayLine = (String, Long, Long, Long, Long)
    val pays: List[((String, String, String, Option[String], String, Long, String, LocalDate), List[PayLine])] = if !modules("ap") then Nil else
      q("""SELECT p.payment_id, p.vendor_id, v.name, v.gstin, p.currency, p.amount_cents, coalesce(p.bank_ref,''), coalesce(r.released_at, r.created_at)::date
           FROM payments p JOIN vendors v USING (vendor_id) JOIN payment_runs r USING (run_id)
           WHERE p.tenant_id=? AND p.status='settled' AND coalesce(r.released_at, r.created_at)::date >= ? ORDER BY p.payment_id""", tenant, from)(r =>
        (r.getString(1), r.getString(2), r.getString(3), Option(r.getString(4)), r.getString(5), r.getLong(6), r.getString(7), r.getDate(8).toLocalDate))
        .filterNot(p => sent(s"ap:${p._1}"))
        .map(p => p -> q("""SELECT b.vendor_bill_no, l.gross_cents, l.tds_cents, l.other_deductions_cents, l.paid_cents FROM payment_lines l JOIN bills b USING (bill_id)
                            WHERE l.payment_id=? ORDER BY b.vendor_bill_no""", p._1)(r => (r.getString(1), r.getLong(2), r.getLong(3), r.getLong(4), r.getLong(5))))

    // every party a voucher names takes part in matching, not only those with open items
    val (_, openParties, _) = own(tenant, modules)
    val named = posts.flatMap(_._2.map(a => OwnParty("ar", a._2, a._3, a._4))) ++ pays.map(p => OwnParty("ap", p._1._2, p._1._3, p._1._4))
    val matched = ledgerKeys(openParties, named, keep, map)
    val bookName = snap.parties.map(p => p.key -> p.name).toMap
    def ledgerFor(side: String, id: String, name: String): String =
      val key = matched.get(side -> id).orElse(map.get(id)).getOrElse(name)
      if c.kind == "tally" then bookName.getOrElse(key, key) else key

    val ar = posts.map { case ((id, ref, ccy, total, day), apps) =>
      val customers = apps.map(a => ledgerFor("ar", a._2, a._3))
      val party = customers.headOption.getOrElse("")
      val reapplied = reappliedFrom(ref).filter(h =>
        q("SELECT count(*) FROM on_account WHERE tenant_id=? AND payment_ref=? AND kind='reapplied'", tenant, h)(_.getLong(1)).head > 0)
      reapplied match
        case Some(h) =>
          check(reapplyJournal(id, ref, h, day, ccy, apps.zip(customers).map((a, led) => (a._1, led, a._5, a._6)), ledgers("deductions")), customers)
        case None =>
          val tds = q("SELECT coalesce(sum(amount_cents),0) FROM tds_receivable WHERE tenant_id=? AND payment_ref=?", tenant, ref)(_.getLong(1)).head
          val chg = q("SELECT coalesce(sum(amount_cents),0) FROM bank_charges WHERE tenant_id=? AND payment_ref=?", tenant, ref)(_.getLong(1)).head
          val held = q("SELECT coalesce(sum(amount_cents),0) FROM on_account WHERE tenant_id=? AND payment_ref=? AND kind='held'", tenant, ref)(_.getLong(1)).head
          val lines = List.newBuilder[Line]
          // the same arithmetic as the SAP journal: bank gets the cash, each invoice is cleared by what it closed
          lines += Line("bank", ledgers("bank"), total + held)
          for ((inv, _, _, _, applied, ded), led) <- apps.zip(customers) do lines += Line("party", led, -(applied + ded), List(Alloc(inv, -(applied + ded), "Agst Ref")))
          val dedPart = apps.map(_._6).sum - tds
          if tds > 0 then lines += Line("tds_receivable", ledgers("tds_receivable"), tds)
          if dedPart > 0 then lines += Line("deductions", ledgers("deductions"), dedPart)
          if chg > 0 then
            lines += Line("bank_charges", ledgers("bank_charges"), chg)
            lines += Line("party", party, -chg, List(Alloc(apps.headOption.map(_._1).getOrElse(ref), -chg, "Agst Ref")))
          if held > 0 then lines += Line("party", party, -held, List(Alloc(ref, -held, "On Account")))
          check(Voucher("ar", id, "Receipt", id.take(40), day, party, ccy, s"i2c receipt $ref", lines.result()), customers)
    }
    val ap = pays.map { case ((id, vendor, name, _, ccy, amount, bankRef, day), lines0) =>
      val led = ledgerFor("ap", vendor, name)
      val tds = lines0.map(_._3).sum
      val other = lines0.map(_._4).sum
      val lines = List.newBuilder[Line]
      for (no, gross, t, o, paid) <- lines0 do lines += Line("party", led, paid + t + o, List(Alloc(no, paid + t + o, "Agst Ref")))
      lines += Line("bank", ledgers("bank"), -amount)
      if tds > 0 then lines += Line("tds_payable", ledgers("tds_payable"), -tds)
      if other > 0 then lines += Line("deductions", ledgers("deductions"), -other)
      check(Voucher("ap", id, "Payment", id.take(40), day, led, ccy, s"i2c payment $id${if bankRef.nonEmpty then s" UTR $bankRef" else ""}", lines.result()), List(led))
    }
    ar ++ ap

  def plannedJson(p: Planned): ujson.Obj = ujson.Obj("side" -> p.v.side, "sourceId" -> p.v.sourceId, "type" -> p.v.vtype, "number" -> p.v.number,
    "date" -> p.v.date.toString, "party" -> p.v.partyLedger, "currency" -> p.v.currency, "amountCents" -> p.v.amount, "balanced" -> p.v.balanced,
    "problems" -> ujson.Arr.from(p.problems.map(ujson.Str(_))),
    "lines" -> ujson.Arr.from(p.v.merged.map(l => ujson.Obj("ledger" -> l.ledger, "debitCents" -> math.max(l.amount, 0L), "creditCents" -> math.max(-l.amount, 0L),
      "bills" -> ujson.Arr.from(l.allocs.map(a => ujson.Str(a.ref))))))) 

  /** Send the ready vouchers (all, or only `only`). Vouchers with problems are never sent. */
  def send(c: Connectors.Connector, by: String, dryRun: Boolean, only: Set[String] = Set.empty, modules: Set[String] = Subscriptions.active()): ujson.Obj =
    Platform.migrate()
    if !c.enabled then throw ToolError("connector_off", s"${c.id} is switched off")
    val company = if c.kind == "tally" then tallyCompany(c) else None
    val all = pending(c, modules).filter(p => only.isEmpty || only(s"${p.v.side}:${p.v.sourceId}"))
    val (ready, blocked) = all.partition(_.problems.isEmpty)
    val preview = c.kind match
      case "tally" => Tally.importEnvelope(ready.take(20).map(p => Tally.voucherXml(p.v, c.tenant)), company)
      case _ => (Mcs.voucherHeader :: ready.take(20).flatMap(p => mcsRows(c, p.v))).mkString("\n")
    if dryRun then
      Audit.log(c.tenant, by, "books.export_previewed", c.id, ujson.Obj("ready" -> ready.size, "blocked" -> blocked.size))
      return ujson.Obj("dryRun" -> true, "ready" -> ready.size, "blocked" -> blocked.size, "sent" -> 0, "failed" -> 0,
        "vouchers" -> ujson.Arr.from(all.take(200).map(plannedJson)), "preview" -> preview)
    var sent = 0; var failed = 0; var file: Option[String] = None
    val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
    def record(p: Planned, status: String, detail: String) =
      exec("""INSERT INTO book_vouchers(tenant_id, connector_id, side, source_id, voucher_type, voucher_no, voucher_date, party, amount_cents, currency, status, detail, by_actor)
              VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT (tenant_id, connector_id, side, source_id) DO UPDATE SET status=EXCLUDED.status, detail=EXCLUDED.detail,
              at=now(), by_actor=EXCLUDED.by_actor""", c.tenant, c.id, p.v.side, p.v.sourceId, p.v.vtype, p.v.number, p.v.date, p.v.partyLedger, p.v.amount, p.v.currency,
        status, detail.take(500), by)
    if ready.nonEmpty then
      if c.kind == "tally" && c.mode == "live" then
        for p <- ready do
          val res = Try(Tally.parseImport(tallyPost(c, Tally.importEnvelope(List(Tally.voucherXml(p.v, c.tenant)), company))))
          res match
            case scala.util.Success(r) if r.errors == 0 && (r.created + r.altered) > 0 => record(p, "sent", s"created ${r.created}, altered ${r.altered}"); sent += 1
            case scala.util.Success(r) => record(p, "failed", (s"Tally: ${r.errors} error(s)" :: r.messages).mkString("; ")); failed += 1
            case scala.util.Failure(e) => record(p, "failed", Option(e.getMessage).getOrElse("error")); failed += 1
      else
        val out = dir("outbox", c.tenant, "books", c.id)
        val (name, body) = c.kind match
          case "tally" => (s"TALLY-VOUCHERS-${c.tenant}-$stamp.xml", Tally.importEnvelope(ready.map(p => Tally.voucherXml(p.v, c.tenant)), company))
          case _ => (s"MCS-VOUCHERS-${c.tenant}-$stamp.csv", (Mcs.voucherHeader :: ready.flatMap(p => mcsRows(c, p.v))).mkString("\n") + "\n")
        Files.writeString(out.resolve(name), body, UTF_8)
        ready.foreach(p => record(p, "file", s"written to $name"))
        sent = ready.size; file = Some(name)
        Outbox.emit(c.tenant, "books.vouchers_exported", name, ujson.Obj("connector" -> c.id, "vouchers" -> ready.size), Some(s"books:${c.tenant}:${c.id}:$stamp"))
    Audit.log(c.tenant, by, "books.exported", c.id, ujson.Obj("kind" -> c.kind, "mode" -> c.mode, "sent" -> sent, "failed" -> failed, "blocked" -> blocked.size,
      "file" -> file.map(ujson.Str(_)).getOrElse(ujson.Null)))
    ujson.Obj("dryRun" -> false, "ready" -> ready.size, "blocked" -> blocked.size, "sent" -> sent, "failed" -> failed,
      "file" -> file.map(ujson.Str(_)).getOrElse(ujson.Null), "vouchers" -> ujson.Arr.from(blocked.take(200).map(plannedJson)), "preview" -> preview)

  private def mcsRows(c: Connectors.Connector, v: Voucher): List[String] =
    val codes: Map[String, String] = c.config.value.get("account_codes").collect { case o: ujson.Obj => o.value.collect { case (k, ujson.Str(x)) => k -> x }.toMap }
      .getOrElse(Map.empty[String, String])
    Mcs.voucherRows(v, c.str("company").getOrElse(""), c.str("year").getOrElse(""),
      if v.vtype == "Journal" then c.str("journal_book").getOrElse("JRNL") else c.str(if v.side == "ar" then "receipt_book" else "payment_book").getOrElse("BANK"), codes)

  // ---------- dashboard ----------
  def dashboard(tenant: String, modules: Set[String]): ujson.Obj =
    Platform.migrate()
    val cs = Connectors.list(tenant).filter(c => kinds(c.kind))
    val base = baseCurrency(tenant)
    val books = cs.map { c =>
      val synced = q("SELECT count(*) FROM book_syncs WHERE tenant_id=? AND connector_id=? AND status='ok'", tenant, c.id)(_.getLong(1)).head > 0
      val r = if synced then Some(reconcileNow(c, modules)) else None
      val planned = if synced then Try(pending(c, modules)) else scala.util.Success(Nil)
      val plan = planned.getOrElse(Nil)
      // why nothing can be exported (no export_from, live Tally without a company), shown instead of an empty list
      val exportError = planned.failed.toOption.orElse(if c.kind == "tally" then Try(tallyCompany(c)).failed.toOption else None)
        .map { case e: ToolError => e.message; case e => Option(e.getMessage).getOrElse(e.getClass.getSimpleName) }
      val syncs = q("""SELECT to_char(started_at,'YYYY-MM-DD HH24:MI'), to_char(finished_at,'YYYY-MM-DD HH24:MI'), status, mode, parties, bills, ar_difference_cents,
                       ap_difference_cents, mismatches, coalesce(detail,''), by_actor FROM book_syncs WHERE tenant_id=? AND connector_id=? ORDER BY id DESC LIMIT 12""", tenant, c.id)(r =>
        ujson.Obj("startedAt" -> r.getString(1), "finishedAt" -> r.getString(2), "status" -> r.getString(3), "mode" -> r.getString(4), "parties" -> r.getInt(5),
          "bills" -> r.getInt(6), "arDifferenceCents" -> r.getLong(7), "apDifferenceCents" -> r.getLong(8), "mismatches" -> r.getInt(9), "detail" -> r.getString(10),
          "by" -> r.getString(11)))
      val vouchers = q("""SELECT side, source_id, voucher_type, voucher_no, voucher_date::text, party, amount_cents, currency, status, coalesce(detail,''),
                          to_char(at,'YYYY-MM-DD HH24:MI'), by_actor FROM book_vouchers WHERE tenant_id=? AND connector_id=? ORDER BY at DESC, source_id LIMIT 100""", tenant, c.id)(r =>
        ujson.Obj("side" -> r.getString(1), "sourceId" -> r.getString(2), "type" -> r.getString(3), "number" -> r.getString(4), "date" -> r.getString(5),
          "party" -> r.getString(6), "amountCents" -> r.getLong(7), "currency" -> r.getString(8), "status" -> r.getString(9), "detail" -> r.getString(10),
          "at" -> r.getString(11), "by" -> r.getString(12)))
      val counts = q("SELECT status, count(*), coalesce(sum(amount_cents),0) FROM book_vouchers WHERE tenant_id=? AND connector_id=? GROUP BY status", tenant, c.id)(r =>
        r.getString(1) -> ujson.Obj("n" -> r.getLong(2), "amountCents" -> r.getLong(3))).toMap
      val (ready, blocked) = plan.partition(_.problems.isEmpty)
      val rows = r.map(_.parties.sortBy(p => (if p.status == "matched" then 1 else 0, -math.abs(p.diff)))).getOrElse(Nil)
      ujson.Obj(
        "connector" -> c.json, "synced" -> synced, "sandboxDir" -> (if c.mode == "sandbox" then sandboxDir(c).toString else ""),
        "summary" -> ujson.Obj.from(sides.filter(modules).map(s => s -> r.map(_.summary(s)).getOrElse(ujson.Null))),
        "parties" -> ujson.Arr.from(rows.take(300).map(p => ujson.Obj("side" -> p.side, "i2cId" -> p.i2cId.getOrElse(""), "i2cName" -> p.i2cName.getOrElse(""),
          "bookKey" -> p.bookKey.getOrElse(""), "bookName" -> p.bookName.getOrElse(""), "matchedBy" -> p.matchedBy, "i2cOpenCents" -> p.i2cOpen,
          "booksOpenCents" -> p.booksOpen, "booksBalanceCents" -> p.booksBalance, "differenceCents" -> p.diff, "status" -> p.status,
          "i2cBills" -> p.i2cBills, "booksBills" -> p.booksBills))),
        "partiesTotal" -> rows.size,
        "mismatches" -> ujson.Arr.from(r.map(_.mismatches).getOrElse(Nil).take(500).map(m => ujson.Obj("side" -> m.side, "kind" -> m.kind, "party" -> m.party,
          "ref" -> m.ref, "i2cOpenCents" -> m.i2cOpen.map(ujson.Num(_)).getOrElse(ujson.Null), "booksOpenCents" -> m.booksOpen.map(ujson.Num(_)).getOrElse(ujson.Null),
          "note" -> m.note))),
        "mismatchesTotal" -> r.map(_.mismatches.size).getOrElse(0),
        "exports" -> ujson.Obj("ready" -> ready.size, "readyCents" -> ready.map(_.v.amount).sum, "blocked" -> blocked.size,
          "byStatus" -> ujson.Obj.from(counts.toList), "blockedItems" -> ujson.Arr.from(blocked.take(50).map(plannedJson)),
          "readyItems" -> ujson.Arr.from(ready.take(50).map(plannedJson)),
          // what Send sends: exactly the vouchers counted on the page, not whatever is pending when the click arrives
          "readyIds" -> ujson.Arr.from(ready.map(p => ujson.Str(s"${p.v.side}:${p.v.sourceId}"))),
          "exportFrom" -> c.str("export_from").map(ujson.Str(_)).getOrElse(ujson.Null),
          "error" -> exportError.map(ujson.Str(_)).getOrElse(ujson.Null)),
        "syncs" -> ujson.Arr.from(syncs), "vouchers" -> ujson.Arr.from(vouchers))
    }
    ujson.Obj("tenant" -> tenant, "baseCurrency" -> base, "modules" -> ujson.Arr.from(sides.filter(modules).map(ujson.Str(_))), "books" -> ujson.Arr.from(books))

  // ---------- sandbox sample books ----------
  /** Books made from i2c's open items, with planted differences so the reconciliation has something to show: an old bill
    * the books still carry and, on a side with three or more open items, one bill missing and one with a different amount. */
  object Sample:
    def write(c: Connectors.Connector): Unit =
      val (items, parties, _) = own(c.tenant, Set("ar", "ap"))
      val d = sandboxDir(c)
      val bySide = items.groupBy(_.side)
      val planted = scala.collection.mutable.ListBuffer.empty[Own]
      val bills = sides.flatMap { s =>
        val xs = bySide.getOrElse(s, Nil).sortBy(o => (o.partyId, o.ref))
        // with one or two open items, keep them (a sample must still match something)
        xs.zipWithIndex.flatMap { (o, i) =>
          if i == 0 && xs.size >= 3 then None
          else if i == 1 && xs.size >= 3 then Some(o.copy(open = o.open + 50000))
          else Some(o)
        } ++ xs.headOption.map(o => o.copy(ref = s"OLD-${if s == "ar" then "INV" else "BILL"}-2025-17", open = 1234500, amount = 1234500,
          date = Some(LocalDate.of(2025, 11, 17)), due = Some(LocalDate.of(2025, 12, 17))))
      }
      val code = parties.zipWithIndex.map((p, i) => (p.side, p.id) -> f"${if p.side == "ar" then "D" else "C"}${i + 1}%04d").toMap
      c.kind match
        case "tally" =>
          val grp = s"""<ENVELOPE><BODY><DATA><COLLECTION>
            |<GROUP NAME="Sundry Debtors"><PARENT>Current Assets</PARENT></GROUP>
            |<GROUP NAME="Sundry Creditors"><PARENT>Current Liabilities</PARENT></GROUP>
            |<GROUP NAME="Debtors - Modern Trade"><PARENT>Sundry Debtors</PARENT></GROUP>
            |</COLLECTION></DATA></BODY></ENVELOPE>""".stripMargin
          val led = parties.map { p =>
            val bal = bills.filter(b => b.side == p.side && b.partyId == p.id).map(_.open).sum
            val signed = if p.side == "ar" then -bal else bal
            s"""<LEDGER NAME="${esc(p.name)}"><PARENT>${if p.side == "ar" then "Debtors - Modern Trade" else "Sundry Creditors"}</PARENT><CLOSINGBALANCE>${rupees(signed)}</CLOSINGBALANCE>${p.gstin.map(g => s"<PARTYGSTIN>$g</PARTYGSTIN>").getOrElse("")}</LEDGER>"""
          }
          val bl = bills.map { b =>
            val p = parties.find(x => x.side == b.side && x.id == b.partyId).get
            val signed = if b.side == "ar" then -b.open else b.open
            s"""<BILL NAME="${esc(b.ref)}"><PARENT>${esc(p.name)}</PARENT><BILLDATE>${b.date.map(tallyDate).getOrElse("")}</BILLDATE><BILLDUEDATE>${b.due.map(tallyDate).getOrElse("")}</BILLDUEDATE><CLOSINGBALANCE>${rupees(signed)}</CLOSINGBALANCE></BILL>"""
          }
          def env(xs: List[String]) = "<ENVELOPE><BODY><DATA><COLLECTION>\n" + xs.mkString("\n") + "\n</COLLECTION></DATA></BODY></ENVELOPE>\n"
          Files.writeString(d.resolve("groups.xml"), grp, UTF_8)
          Files.writeString(d.resolve("ledgers.xml"), env(led), UTF_8)
          Files.writeString(d.resolve("bills.xml"), env(bl), UTF_8)
        case _ =>
          val dmy = DateTimeFormatter.ofPattern("dd/MM/yyyy")
          val ps = parties.map { p =>
            val bal = bills.filter(b => b.side == p.side && b.partyId == p.id).map(_.open).sum
            Mcs.csvRow(Seq(code((p.side, p.id)), p.name, p.gstin.getOrElse(""), if p.side == "ar" then "SD" else "SC", p.side, rupees(if p.side == "ar" then bal else -bal)))
          }
          val os = bills.map(b => Mcs.csvRow(Seq(b.side, if b.side == "ar" then "SALE" else "PURC", code((b.side, b.partyId)), b.ref, b.date.map(_.format(dmy)).getOrElse(""),
            b.due.map(_.format(dmy)).getOrElse(""), rupees(b.amount.max(b.open)), rupees(b.amount.max(b.open) - b.open))))
          Files.writeString(d.resolve("parties.csv"), (Mcs.partiesHeader :: ps).mkString("\n") + "\n", UTF_8)
          Files.writeString(d.resolve("outstanding.csv"), (Mcs.outstandingHeader :: os).mkString("\n") + "\n", UTF_8)
      Files.writeString(d.resolve("README.txt"),
        s"""Sample books for connector ${c.id} (${c.kind}), made from i2c's open items on ${LocalDate.now()}.
           |Planted differences per side: one old bill is added; with three or more open items, the first is also left out and the second is off by 500.00.
           |Replace these files with your own export (same names) to reconcile against your real books; delete them to make a new sample.
           |""".stripMargin, UTF_8)
