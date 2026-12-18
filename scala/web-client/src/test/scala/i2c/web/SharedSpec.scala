package i2c.web

import i2c.api.*
import upickle.default.{read, write}

/** Runs on Node through Scala.js: the shared rules behave the same in the browser as on the JVM. */
class SharedSpec extends munit.FunSuite:
  test("money: lakh/crore for rupees, thousands for dollars") {
    assertEquals(Money.format(3_225_592_372L, "INR"), "₹3,22,55,923.72")
    assertEquals(Money.format(48_731_042L, "USD"), "$487,310.42")
    assertEquals(Money.format(-1_500L, "INR"), "-₹15.00")
    assertEquals(Money.short(3_063_375_000L, "INR"), "₹3.06 Cr")
    assertEquals(Money.short(41_289_800L, "INR"), "₹4.13 L")
    assertEquals(Money.short(188_777_457L, "USD"), "$1.89M")
  }

  test("models round-trip, and paise above 2^31 survive JSON") {
    val r = CaseRow("CASE-1", "UTR1", Some("KIR-001"), "INR", 3_063_375_000L, Some("RTGS"), Some("camt.054"), "posted", "clean", 0.99, "2026-12-17 09:00")
    assertEquals(read[CaseRow](write(r)), r)
    assert(write(r).contains("3063375000"))
  }

  test("file names and approvers") {
    assert(Rules.validFileName("hdfc-camt053-20261217.xml"))
    assert(!Rules.validFileName("../etc/passwd"))
    assert(!Rules.validFileName(".hidden"))
    assert(!Rules.validApprover(" "))
    assertEquals(Formats.guess("HDFC.sta"), "SWIFT MT940/942")
  }

  test("GSTIN, PAN, IFSC and BIC checks") {
    assert(Validate.gstin("27AAPFU0939F1ZV"))   // GSTN's published example
    assert(Validate.gstin("29AAGCB7383J1Z4"))
    assert(!Validate.gstin("27AAPFU0939F1ZX"))  // wrong check character
    assert(!Validate.gstin("27AAPFU0939F1Z"))   // too short
    assert(Validate.pan("AAPFU0939F"))
    assert(!Validate.pan("AAPXU0939F"))         // 4th letter must be a holder type
    assert(Validate.ifsc("HDFC0000123")); assert(!Validate.ifsc("HDFC1000123"))
    assert(Validate.bic("HDFCINBB")); assert(Validate.bic("DEUTDEFF500"))
  }

  test("CSV: quotes, commas and newlines inside fields") {
    val rows = Csv.parse("a,b,c\n\"x, y\",\"say \"\"hi\"\"\",\"two\nlines\"\r\n\n1,2,3")
    assertEquals(rows, List(List("a", "b", "c"), List("x, y", "say \"hi\"", "two\nlines"), List("1", "2", "3")))
  }

  test("amounts and dates for imports") {
    assertEquals(Import.money("1,18,000.00"), Some(11_800_000L))
    assertEquals(Import.money("₹25,00,000"), Some(250_000_000L))
    assertEquals(Import.money("12.5"), Some(1250L))
    assertEquals(Import.money("12.345"), None)
    assertEquals(Import.date("05/03/2026"), Some("2026-03-05"))    // DD/MM/YYYY
    assertEquals(Import.date("2028-02-29"), Some("2028-02-29"))
    assertEquals(Import.date("2026-02-29"), None)
  }

  test("import samples pass their own checks; bad rows are reported by line and field") {
    for k <- Import.kinds do
      val known = if k == "invoices" then Set("C001") else if k == "bills" then Set("V001") else Set.empty[String]
      assertEquals(Import.check(k, Import.samples(k), "INR", known)._2, Nil, k)
    val bad = "customer_id,name,gstin\nC1,Good,27AAPFU0939F1ZV\nC2,,27AAPFU0939F1ZX\nC1,Dup,\n"
    val errs = Import.check("customers", bad, "INR", Set.empty)._2
    assert(errs.exists(e => e.line == 3 && e.field == "name"))
    assert(errs.exists(e => e.line == 3 && e.field == "gstin"))
    assert(errs.exists(e => e.line == 4 && e.field == "customer_id"))
    val inv = "invoice_id,customer_id,invoice_date,due_date,amount\nI1,NOPE,2026-12-01,2026-11-01,100\n"
    val ie = Import.check("invoices", inv, "INR", Set("C001"))._2.map(_.field).toSet
    assertEquals(ie, Set("customer_id", "due_date"))
    assert(Import.check("customers", "name\nX\n", "INR", Set.empty)._2.head.message.contains("required column"))
  }

  test("synthetic data can only target synth-* tenants") {
    assert(Admin.checkSynth(SynthRequest("synth-load", 2000, 24, 1500, 42)).isEmpty)
    assert(Admin.checkSynth(SynthRequest("acme-in", 2000, 24, 1500, 42)).exists(_.contains("synth-")))
    assert(Admin.checkSynth(SynthRequest("synth-x", 5, 24, 1500, 42)).exists(_.contains("customers")))
  }
