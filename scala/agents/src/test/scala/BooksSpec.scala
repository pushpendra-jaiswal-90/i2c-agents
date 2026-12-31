package i2c.agents

import java.time.LocalDate
import Books.*

/** Bookkeeping connectors without a database: reading Tally and MCSCA data, reconciling it with i2c, and the vouchers
  * that go back. tests/bookkeeping.sh runs the same code against a Tally stand-in, MariaDB with MCSCA's tables and the API. */
class BooksSpec extends munit.FunSuite:
  test("amounts: signs, Dr and Cr suffixes, Indian grouping, rounding to paise") {
    assertEquals(paise("-1,25,000.50"), -12500050L)
    assertEquals(paise("1000"), 100000L)
    assertEquals(paise("1000.00 Dr"), -100000L)
    assertEquals(paise("-1000.00 Cr"), 100000L)
    assertEquals(paise("₹ 12.345"), 1235L)
    assertEquals(paise(""), 0L)
    assertEquals(rupees(-123456L), "-1234.56")
    intercept[ToolError](paise("abc"))
  }

  test("dates in Tally and MCSCA formats") {
    assertEquals(date("20261201"), Some(LocalDate.of(2026, 12, 1)))
    assertEquals(date("1-Dec-2026"), Some(LocalDate.of(2026, 12, 1)))
    assertEquals(date("05/11/2026"), Some(LocalDate.of(2026, 11, 5)))
    assertEquals(date(""), None)
    assertEquals(date("someday"), None)
  }

  test("names match across legal suffixes and punctuation") {
    assertEquals(normName("Kirana King Pvt. Ltd."), normName("KIRANA KING PRIVATE LIMITED"))
    assertEquals(normName("The A & B Traders"), normName("A and B Traders"))
    assertNotEquals(normName("Alpha Traders"), normName("Alpha Trading"))
  }

  val groupsXml = """<ENVELOPE><BODY><DATA><COLLECTION>
    <GROUP NAME="Sundry Debtors"><PARENT>Current Assets</PARENT></GROUP>
    <GROUP NAME="Mumbai Debtors"><PARENT>Sundry Debtors</PARENT></GROUP>
    <GROUP NAME="Sundry Creditors"><PARENT>Current Liabilities</PARENT></GROUP>
    </COLLECTION></DATA></BODY></ENVELOPE>"""
  val ledgersXml = """<ENVELOPE><BODY><DATA><COLLECTION>
    <LEDGER NAME="Kirana King Pvt Ltd"><PARENT>Mumbai Debtors</PARENT><CLOSINGBALANCE>-150000.00</CLOSINGBALANCE><PARTYGSTIN>27AAACK1234A1Z5</PARTYGSTIN></LEDGER>
    <LEDGER NAME="Steel Supply Co"><PARENT>Sundry Creditors</PARENT><CLOSINGBALANCE>80000.00</CLOSINGBALANCE></LEDGER>
    <LEDGER NAME="HDFC Bank"><PARENT>Bank Accounts</PARENT><CLOSINGBALANCE>-5000000.00</CLOSINGBALANCE></LEDGER>
    <LEDGER><NAME.LIST><NAME>Old Customer&#4;</NAME></NAME.LIST><PARENT>Sundry Debtors</PARENT><CLOSINGBALANCE>-1000.00</CLOSINGBALANCE></LEDGER>
    </COLLECTION></DATA></BODY></ENVELOPE>"""
  val billsXml = """<ENVELOPE><BODY><DATA><COLLECTION>
    <BILL NAME="INV-1"><PARENT>Kirana King Pvt Ltd</PARENT><BILLDATE>20261101</BILLDATE><CLOSINGBALANCE>-100000.00</CLOSINGBALANCE></BILL>
    <BILL NAME="INV-2"><PARENT>Kirana King Pvt Ltd</PARENT><BILLDATE>20261105</BILLDATE><CLOSINGBALANCE>-50000.00</CLOSINGBALANCE></BILL>
    <BILL NAME="SS/77"><PARENT>Steel Supply Co</PARENT><BILLDATE>1-Nov-2026</BILLDATE><CLOSINGBALANCE>80000.00</CLOSINGBALANCE></BILL>
    </COLLECTION></DATA></BODY></ENVELOPE>"""

  test("Tally: groups walk up to Sundry Debtors and Creditors; debit balances become receivables") {
    val g = Tally.parseGroups(groupsXml)
    assertEquals(Tally.sideOf("Mumbai Debtors", g, Set("Sundry Debtors"), Set("Sundry Creditors")), Some("ar"))
    assertEquals(Tally.sideOf("Bank Accounts", g, Set("Sundry Debtors"), Set("Sundry Creditors")), None)
    val s = Tally.snapshot(g, Tally.parseLedgers(ledgersXml), Tally.parseBills(billsXml), Set("Sundry Debtors"), Set("Sundry Creditors"))
    assertEquals(s.parties.map(p => (p.side, p.key, p.balance)).sorted,
      List(("ap", "Steel Supply Co", 8000000L), ("ar", "Kirana King Pvt Ltd", 15000000L), ("ar", "Old Customer", 100000L)))
    assertEquals(s.parties.find(_.key == "Kirana King Pvt Ltd").flatMap(_.gstin), Some("27AAACK1234A1Z5"))
    assertEquals(s.bills.map(b => (b.side, b.ref, b.open)).sorted, List(("ap", "SS/77", 8000000L), ("ar", "INV-1", 10000000L), ("ar", "INV-2", 5000000L)))
  }

  test("Tally: export requests are well-formed and name the company") {
    val x = scala.xml.XML.loadString(Tally.ledgersRequest(Some("Acme & Sons")))
    assertEquals((x \\ "SVCURRENTCOMPANY").text, "Acme & Sons")
    assertEquals((x \\ "TYPE").map(_.text).toList, List("Collection", "Ledger"))
    assertEquals((x \\ "SVEXPORTFORMAT").text, "$$SysName:XML")
  }

  test("Tally: import results, success and line errors") {
    assertEquals(Tally.parseImport("<RESPONSE><CREATED>1</CREATED><ALTERED>0</ALTERED><ERRORS>0</ERRORS></RESPONSE>"), Tally.ImportResult(1, 0, 0, Nil))
    val bad = Tally.parseImport("<ENVELOPE><BODY><DATA><IMPORTRESULT><CREATED>0</CREATED><ERRORS>1</ERRORS><LINEERROR>Ledger 'X' does not exist!</LINEERROR></IMPORTRESULT></DATA></BODY></ENVELOPE>")
    assertEquals(bad.errors, 1); assertEquals(bad.messages, List("Ledger 'X' does not exist!"))
  }

  val receipt = Voucher("ar", "POST-1", "Receipt", "POST-1", LocalDate.of(2026, 12, 18), "Kirana King Pvt Ltd", "INR", "i2c receipt UTR1 & co", List(
    Line("bank", "HDFC Bank", 9800000L),
    Line("party", "Kirana King Pvt Ltd", -10000000L, List(Alloc("INV-1", -10000000L, "Agst Ref"))),
    Line("tds_receivable", "TDS Receivable", 100000L),
    Line("deductions", "Discount Allowed", 100000L)))

  test("vouchers: balanced, merged per ledger, Tally signs (debit negative, deemed positive)") {
    assert(receipt.balanced)
    assertEquals(receipt.amount, 10000000L)
    val x = scala.xml.XML.loadString(Tally.importEnvelope(List(Tally.voucherXml(receipt, "acme-in")), Some("Acme")))
    val v = (x \\ "VOUCHER").head
    assertEquals(v \@ "REMOTEID", "i2c:acme-in:ar:POST-1")
    assertEquals(v \@ "VCHTYPE", "Receipt")
    assertEquals((v \ "DATE").text, "20261218")
    assertEquals((v \ "NARRATION").text, "i2c receipt UTR1 & co")
    val entries = (v \ "ALLLEDGERENTRIES.LIST").map(e => ((e \ "LEDGERNAME").text, (e \ "ISDEEMEDPOSITIVE").text, (e \ "AMOUNT").text)).toList
    assertEquals(entries.find(_._1 == "HDFC Bank"), Some(("HDFC Bank", "Yes", "-98000.00")))
    assertEquals(entries.find(_._1 == "Kirana King Pvt Ltd"), Some(("Kirana King Pvt Ltd", "No", "100000.00")))
    assertEquals(entries.map(e => BigDecimal(e._3)).sum, BigDecimal(0))
    val alloc = (v \\ "BILLALLOCATIONS.LIST").head
    assertEquals(((alloc \ "NAME").text, (alloc \ "BILLTYPE").text, (alloc \ "AMOUNT").text), ("INV-1", "Agst Ref", "100000.00"))
    val twoInvoices = receipt.copy(lines = receipt.lines :+ Line("party", "Kirana King Pvt Ltd", -50000L, List(Alloc("INV-2", -50000L, "Agst Ref"))) :+
      Line("bank", "HDFC Bank", 50000L))
    assertEquals(twoInvoices.merged.count(_.ledger == "Kirana King Pvt Ltd"), 1)
    assertEquals(twoInvoices.merged.find(_.ledger == "Kirana King Pvt Ltd").get.allocs.map(_.ref), List("INV-1", "INV-2"))
    assert(!receipt.copy(lines = receipt.lines.drop(1)).balanced)
  }

  test("MCSCA: CSV with quotes, debit-positive balances, outstanding = amount - settled") {
    val parties = Mcs.parseCsv("accd,acname,gstin,grpcd,side,clbal\nD0001,\"Kirana King, Mumbai\",27AAACK1234A1Z5,SD,ar,1500.00\nC0001,Steel Supply Co,,SC,ap,-800.00\nX1,Cash,,CA,,10\n")
    val out = Mcs.parseCsv("side,bkcd,accd,vono,trdt,duedt,amnt,settled\nar,SALE,D0001,INV-1,01/11/2026,01/12/2026,1500.00,500.00\nap,PURC,C0001,SS/77,01/11/2026,,800.00,0\n")
    val s = Mcs.snapshot(parties, out)
    assertEquals(s.parties.map(p => (p.side, p.key, p.name, p.balance)).sorted,
      List(("ap", "C0001", "Steel Supply Co", 80000L), ("ar", "D0001", "Kirana King, Mumbai", 150000L)))
    assertEquals(s.bills.map(b => (b.ref, b.amount, b.open, b.due)).sorted,
      List(("INV-1", 150000L, 100000L, Some(LocalDate.of(2026, 12, 1))), ("SS/77", 80000L, 80000L, None)))
    val rows = Mcs.voucherRows(receipt, "01", "2026", "BANK", Map("HDFC Bank" -> "B0001"))
    assertEquals(rows.head, "01,2026,BANK,18/12/2026,POST-1,D,B0001,HDFC Bank,98000.00,,i2c receipt UTR1 & co")
    assert(rows.exists(_.contains(",C,Kirana King Pvt Ltd,Kirana King Pvt Ltd,100000.00,INV-1,")))
  }

  test("reconcile: matched by GSTIN, name or map; each kind of difference is reported once") {
    val ownParties = List(OwnParty("ar", "KIR-001", "Kirana King Private Limited", Some("27AAACK1234A1Z5")),
      OwnParty("ar", "NEW-9", "New Shop", None), OwnParty("ap", "V-STEEL", "Steel Supply Company", None),
      OwnParty("ar", "RAJ-1", "Raj Stores", None))
    val own = List(
      Own("ar", "KIR-001", "Kirana King Private Limited", Some("27AAACK1234A1Z5"), "INV-1", 10000000L, 10000000L, None, None),
      Own("ar", "KIR-001", "Kirana King Private Limited", Some("27AAACK1234A1Z5"), "INV-2", 4000000L, 5000000L, None, None),
      Own("ar", "KIR-001", "Kirana King Private Limited", Some("27AAACK1234A1Z5"), "INV-3", 70000L, 70000L, None, None),
      Own("ar", "NEW-9", "New Shop", None, "INV-9", 50000L, 50000L, None, None),
      Own("ar", "RAJ-1", "Raj Stores", None, "inv 10", 2000L, 2000L, None, None),
      Own("ap", "V-STEEL", "Steel Supply Company", None, "SS/77", 8000000L, 8000000L, None, None))
    val snap = Snapshot(List(
      Party("ar", "Kirana King Pvt Ltd", "Kirana King Pvt Ltd", Some("27AAACK1234A1Z5"), 15000000L),
      Party("ar", "Rajesh Stores (Pune)", "Rajesh Stores (Pune)", None, 2000L),
      Party("ar", "Closed Customer", "Closed Customer", None, 9900L),
      Party("ap", "Steel Supply Co", "Steel Supply Co", None, 8000000L)), List(
      Bill("ar", "Kirana King Pvt Ltd", "INV-1", None, None, 10000000L, 10000000L),
      Bill("ar", "Kirana King Pvt Ltd", "INV-2", None, None, 5000000L, 5000000L),
      Bill("ar", "Kirana King Pvt Ltd", "INV-0", None, None, 30000L, 30000L),
      Bill("ar", "Rajesh Stores (Pune)", "INV10", None, None, 2000L, 2000L),
      Bill("ap", "Steel Supply Co", "SS/77", None, None, 8000000L, 8000000L)), "test")
    val r = reconcile(own, ownParties, snap, Map("RAJ-1" -> "Rajesh Stores (Pune)"))
    val kir = r.parties.find(_.i2cId.contains("KIR-001")).get
    assertEquals((kir.matchedBy, kir.i2cOpen, kir.booksBalance, kir.status), ("gstin", 14070000L, 15000000L, "differs"))
    assertEquals(r.parties.find(_.i2cId.contains("RAJ-1")).map(p => (p.matchedBy, p.status)), Some(("map", "matched")))
    assertEquals(r.parties.find(_.i2cId.contains("V-STEEL")).map(p => (p.matchedBy, p.status)), Some(("name", "matched")))
    assertEquals(r.mismatches.map(m => (m.side, m.kind, m.ref)).sorted, List(
      ("ar", "amount_differs", "INV-2"), ("ar", "missing_in_books", "INV-3"), ("ar", "missing_in_i2c", "INV-0"),
      ("ar", "party_not_in_books", ""), ("ar", "party_only_in_books", "")))
    assertEquals(r.summary("ap")("difference").num.toLong, 0L)
    assertEquals(r.summary("ar")("mismatches").num.toInt, 5)
  }

  test("reconcile: one book ledger is never matched to two parties") {
    val ps = List(OwnParty("ar", "A", "Alpha Traders", None), OwnParty("ar", "B", "Alpha Traders", None))
    val own = List(Own("ar", "A", "Alpha Traders", None, "I1", 100L, 100L, None, None), Own("ar", "B", "Alpha Traders", None, "I2", 100L, 100L, None, None))
    val r = reconcile(own, ps, Snapshot(List(Party("ar", "Alpha Traders", "Alpha Traders", None, 200L)), Nil, ""), Map.empty)
    assertEquals(r.parties.count(_.bookKey.contains("Alpha Traders")), 1)
    assertEquals(r.mismatches.count(_.kind == "party_not_in_books"), 1)
  }
