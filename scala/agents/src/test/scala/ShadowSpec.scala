package i2c.agents

class ShadowSpec extends munit.FunSuite:
  val item=ujson.Obj("amount_cents"->1000,"currency"->"INR","bank_ref"->"test")
  val proposal=ujson.Obj("exception_type"->"clean","confidence"->1,
    "applications"->ujson.Arr(ujson.Obj("invoice_id"->"inv","applied_cents"->1000)))
  val settings=TenantSettings(true,0.9,false,None,"")
  def check(p:ujson.Obj,open:Long=1000L)=Trust.evaluate("test",p,settings,"customer",item,proposal,
    Seq(ujson.Obj("invoice_id"->"inv","open_cents"->open)),Nil,Seq(1000L))

  test("fresh firms record seven controls and no posting"):
    val p=Policy.defaults("INR")
    val out=check(p)
    assertEquals(out.action,"shadow")
    assertEquals(out.controls.size,7)
    assert(out.candidate)
    assert(!check(p,999).candidate)
    p("kill_switches")("cash_application")=true
    assert(!check(p).candidate)
    p("kill_switches")("cash_application")=false
    p("period_freeze")("active")=true
    assert(!check(p).candidate)

  test("promotion preserves the decision fingerprint but a threshold change invalidates it"):
    val p=Policy.defaults("INR")
    val before=EvalGate.scope(p,settings)
    p("autonomy")("cash_application")="auto"
    assertEquals(EvalGate.scope(p,settings),before)
    p("thresholds")("clean")=0.99
    assertNotEquals(EvalGate.scope(p,settings),before)

  test("latest decision scoped by company, exception, processor and policy"):
    assume(sys.env.get("I2C_SHADOW_TEST_DB").contains("isolated") && sys.env.contains("I2C_MODEL_REVISION"))
    val p=Policy.defaults("INR")
    val ref=java.util.UUID.randomUUID.toString
    val report=ujson.Obj("source"->"bank","scope"->EvalGate.scope(p,settings),"exception"->"clean")
    def insert(id:String,ok:Boolean)=Db.use(c=>Db.exec(c,"INSERT INTO eval_reports(id,tenant_id,result,passed) VALUES(?,?,?::jsonb,?)",id,"acme-in",report.render(),ok))
    try
      insert(ref,true)
      assert(EvalGate.canPromote("acme-in",p,settings))
      assert(!EvalGate.canPromote("acme-us",p,settings))
      assert(!EvalGate.authorized("acme-in","short_pay",p,settings))
      assert(!EvalGate.authorized("acme-in","clean",p,settings,"processor:razorpay"))
      assert(!EvalGate.authorized("acme-in","clean",p,settings.copy(minConfidence=0.95),"bank"))
      insert(ref+"fail",false)
      assert(!EvalGate.canPromote("acme-in",p,settings))
    finally Db.use(c=>Db.exec(c,"DELETE FROM eval_reports WHERE id IN (?,?)",ref,ref+"fail"))
