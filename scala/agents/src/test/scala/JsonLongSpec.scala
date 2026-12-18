package i2c.agents

class JsonLongSpec extends munit.FunSuite:
  test("a Long in a ujson.Obj is a JSON number, not a string") {
    val amount: Long = 48_731_042L
    assertEquals(ujson.Obj("amount_cents" -> amount).render(), """{"amount_cents":48731042}""")
    assertEquals(ujson.Obj("first" -> "x", "amount_cents" -> amount, "n" -> 3).render(), """{"first":"x","amount_cents":48731042,"n":3}""")
    val o = ujson.Obj(); o("t") = amount
    assertEquals(o.render(), """{"t":48731042}""")
  }

class MoneySpec extends munit.FunSuite:
  test("rupees use lakh/crore grouping, dollars use thousands") {
    assertEquals(Explain.money(3_225_592_372L, "INR"), "₹3,22,55,923.72")
    assertEquals(Explain.money(48_731_042L, "USD"), "$487,310.42")
    assertEquals(Explain.money(-1_500L, "INR"), "-₹15.00")
    assertEquals(Explain.money(99L, "EUR"), "EUR 0.99")
  }
