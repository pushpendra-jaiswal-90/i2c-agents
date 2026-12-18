class ApLogicSpec extends munit.FunSuite:
  test("TDS is rounded to the nearest rupee"):
    assertEquals(ApLogic.tds(10_000_000L, 200), 2_000_00L)    // 2% of ₹1,00,000 = ₹2,000
    assertEquals(ApLogic.tds(1_234_500L, 1000), 1_235_00L)    // 10% of ₹12,345 = 1,234.50 -> 1,235
  test("rail by amount and currency"):
    assertEquals(ApLogic.rail("INR", 20_000_000L, None, false, true), "RTGS")
    assertEquals(ApLogic.rail("INR", 19_999_999L, None, false, true), "NEFT")
    assertEquals(ApLogic.rail("INR", 5_000_00L, None, true, false), "UPI")
    assertEquals(ApLogic.rail("EUR", 5_000_00L, None, false, true), "SWIFT")
    assertEquals(ApLogic.rail("INR", 5_000_00L, Some("IMPS"), false, true), "IMPS")
