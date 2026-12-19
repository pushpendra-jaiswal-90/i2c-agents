package gateway

class PolicySpec extends munit.FunSuite:
  val policy = Policy(
    thresholds = Map("USD" -> 25_000_000L, "INR" -> 2_000_000_000L, "default" -> 25_000_000L),
    allow = Map(
      "cash-application" -> Set("erp-ar/get_open_items", "erp-ar/post_application"),
      "ap-payments" -> Set("erp-ap/release_payment_run")),
    writeTools = Map(
      "erp-ar/post_application" -> WriteTool("total_cents", Some("currency"), alwaysApprove = false),
      "erp-ap/release_payment_run" -> WriteTool("total_cents", Some("currency"), alwaysApprove = true)))
  val noApprovals: (String, String, Long) => Boolean = (_, _, _) => false
  val us = Some("acme-us")
  def call(total: Long, ccy: String = "USD", extra: Seq[(String, ujson.Value)] = Nil) =
    ujson.Obj.from(Seq("tenant_id" -> ujson.Str("acme-us"), "total_cents" -> ujson.Num(total.toDouble), "currency" -> ujson.Str(ccy), "dry_run" -> ujson.False) ++ extra)

  test("blocks an agent outside its scope"):
    assertEquals(policy.decide(Some("ap-payments"), us, "erp-ar", "post_application", call(1), noApprovals),
      Decision.Block("tool_not_permitted", "agent ap-payments may not call erp-ar/post_application"))

  test("blocks calls with no agent identity"):
    assert(policy.decide(None, us, "erp-ar", "get_open_items", ujson.Obj(), noApprovals).isInstanceOf[Decision.Block])

  test("blocks a call for another tenant"):
    assertEquals(policy.decide(Some("cash-application"), Some("acme-in"), "erp-ar", "get_open_items", ujson.Obj("tenant_id" -> "acme-us"), noApprovals),
      Decision.Block("tenant_mismatch", "run is for tenant acme-in, call names acme-us"))
    assert(policy.decide(Some("cash-application"), None, "erp-ar", "get_open_items", ujson.Obj("tenant_id" -> "acme-us"), noApprovals).isInstanceOf[Decision.Block])

  test("allows a write under the threshold"):
    assertEquals(policy.decide(Some("cash-application"), us, "erp-ar", "post_application", call(100_000), noApprovals), Decision.Allow)

  test("thresholds are per currency"):
    // ₹1 crore is under the ₹2 crore INR threshold, though it is far above the USD number
    assertEquals(policy.decide(Some("cash-application"), us, "erp-ar", "post_application", call(1_000_000_000L, "INR"), noApprovals), Decision.Allow)
    policy.decide(Some("cash-application"), us, "erp-ar", "post_application", call(3_000_000_000L, "INR"), noApprovals) match
      case Decision.Block(code, _) => assertEquals(code, "approval_required")
      case other => fail(s"expected block, got $other")

  test("requires approval above the threshold"):
    policy.decide(Some("cash-application"), us, "erp-ar", "post_application", call(48_731_042), noApprovals) match
      case Decision.Block(code, _) => assertEquals(code, "approval_required")
      case other => fail(s"expected block, got $other")

  test("payment runs always need approval, whatever the amount"):
    policy.decide(Some("ap-payments"), us, "erp-ap", "release_payment_run", call(100), noApprovals) match
      case Decision.Block(code, _) => assertEquals(code, "approval_required")
      case other => fail(s"expected block, got $other")

  test("dry runs never need approval"):
    val args = ujson.Obj("tenant_id" -> "acme-us", "total_cents" -> 48_731_042, "currency" -> "USD", "dry_run" -> true)
    assertEquals(policy.decide(Some("cash-application"), us, "erp-ar", "post_application", args, noApprovals), Decision.Allow)

  test("a valid token for the exact currency and amount passes the gate"):
    val ok: (String, String, Long) => Boolean = (t, c, a) => t == "tok-1" && c == "USD" && a == 48_731_042
    assertEquals(policy.decide(Some("cash-application"), us, "erp-ar", "post_application",
      call(48_731_042, extra = Seq("approval_token" -> ujson.Str("tok-1"))), ok), Decision.Allow)
    assertEquals(policy.decide(Some("cash-application"), us, "erp-ar", "post_application",
      call(48_731_043, extra = Seq("approval_token" -> ujson.Str("tok-1"))), ok),
      Decision.Block("approval_invalid", "approval token does not cover USD 48731043"))

  test("a dry_run flag cannot waive mandatory release approval"):
    val args = call(100, extra = Seq("dry_run" -> ujson.True))
    assert(policy.decide(Some("ap-payments"), us, "erp-ap", "release_payment_run", args, noApprovals).isInstanceOf[Decision.Block])
