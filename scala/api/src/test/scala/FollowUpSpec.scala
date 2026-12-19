package i2c.server

class FollowUpSpec extends munit.FunSuite:
  import FollowUpPolicy.*
  val base = Facts(0,15,"",0,false,false,false,false,false)
  test("follow-ups escalate one step at a time within the due-date cap"):
    assertEquals((0 to 4).map(n => decide(base.copy(count=n)).level).toList,List(1,2,3,4,5))
    assertEquals(List(-3,0,3,7,15).map(days => decide(base.copy(count=4,late=days)).level),List(1,2,3,4,5))
    assertEquals(decide(base.copy(count=2,punctual=true)).level,2)
    assertEquals(decide(base.copy(count=2,partial=true)).level,1)
    assertEquals(decide(base.copy(count=1,broken=1,status="missed")).level,3)
  test("pause or review before escalation"):
    for status <- List("promise","paid","dispute","settled") do
      intercept[Api.HttpError](check(decide(base.copy(status=status)),1))
    for facts <- List(base.copy(late=30),base.copy(late=45),base.copy(count=5),base.copy(broken=2)) do
      assert(decide(facts).review)
      check(decide(facts.copy(reviewed=true)),1)
    intercept[Api.HttpError](check(decide(base.copy(recent=true,reviewed=true)),1))
    intercept[Api.HttpError](check(decide(base),5))
  test("only operators or individual owners enroll, only managers or owners review"):
    for role <- List("operator","manager","viewer","approver","treasury","individual") do
      val user=Access.Member("Me",role,Set("one"))
      for op <- List("enroll","delete","preview") do
        if role=="operator" || role=="individual" then user.check("POST",List("voice",op))
        else intercept[Api.HttpError](user.check("POST",List("voice",op)))
      if role=="manager" || role=="individual" then user.check("POST",List("collections","review"))
      else intercept[Api.HttpError](user.check("POST",List("collections","review")))
