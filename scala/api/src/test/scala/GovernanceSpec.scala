package i2c.server

import i2c.agents.{EvalGate, Policy, Roles}
import java.nio.file.{Files, Path, Paths}
import scala.jdk.CollectionConverters.*

/** Architecture rules from the TOGAF document, checked on every build: layering, a single ledger writer, every route
  * guarded by a named permission, segregation of duties, and the direction of policy changes. */
class GovernanceSpec extends munit.FunSuite:
  /** The sbt build root (the folder holding build.sbt), wherever the test runner was started. */
  private val root: Path =
    Iterator.iterate(Paths.get("").toAbsolutePath)(_.getParent).takeWhile(_ != null)
      .flatMap(p => List(p, p.resolve("scala"))).find(p => Files.exists(p.resolve("build.sbt"))).get

  private def sources(module: String): List[(Path, String)] =
    val dir = root.resolve(module).resolve("src/main/scala")
    if !Files.exists(dir) then Nil
    else Files.walk(dir).iterator().asScala.filter(_.toString.endsWith(".scala")).map(p => p -> Files.readString(p)).toList

  test("layers: lower modules never depend on higher ones"):
    // shared <- agents <- api; the ERP and gateway services stand alone
    val rules = List(
      "shared" -> List("i2c.agents", "i2c.server"),
      "agents" -> List("i2c.server"),
      "erp-ar" -> List("i2c.agents", "i2c.server"),
      "erp-ap" -> List("i2c.agents", "i2c.server"),
      "gateway" -> List("i2c.agents", "i2c.server"))
    for (module, banned) <- rules; (file, text) <- sources(module); b <- banned do
      assert(!text.linesIterator.exists(l => l.trim.startsWith("import " + b)), s"$file ($module) imports $b")

  test("single ledger writer: only erp-ar changes applications, postings and invoice balances"):
    val writes = List("INSERT INTO applications", "INSERT INTO postings", "UPDATE invoices SET open_cents", "DELETE FROM applications")
    // Synth builds the synthetic demo tenant from scratch (setup, not operation), so it may clear and load the ledger.
    for module <- List("agents", "api", "erp-ap", "gateway"); (file, text) <- sources(module) if file.getFileName.toString != "Synth.scala"; w <- writes do
      assert(!text.toUpperCase.contains(w.toUpperCase), s"$file writes the AR ledger directly ($w); go through erp-ar/post_application")
    val policy = ujson.read(Files.readString(root.resolve("gateway/policy.json")))
    val posters = policy("agents").obj.collect { case (agent, v) if v("allow").arr.exists(_.str == "erp-ar/post_application") => agent }.toSet
    assertEquals(posters, Set("cash-application", "payment-requests"))
    // and the gateway must hold every posting to the approval threshold
    assert(policy("write_tools").obj.contains("erp-ar/post_application"))

  test("every target route names a permission"):
    val src = Files.readString(root.resolve("api/src/main/scala/TargetApi.scala"))
    val body = src.substring(src.indexOf("def route("))
    val Case = """case \("(GET|POST|PUT|DELETE)", List\(([^)]*)\)\)""".r
    val routes = Case.findAllMatchIn(body).map { m =>
      val parts = m.group(2).split(",").map(_.trim).filter(_.nonEmpty).map(p => if p.startsWith("\"") then p.stripPrefix("\"").stripSuffix("\"") else "x").toList
      (m.group(1), parts)
    }.toList
    assert(routes.size > 40, s"found only ${routes.size} routes; did the route syntax change?")
    for (method, path) <- routes do
      // a parameter the permission table matches by literal (approve|reject, reapply|refund ...) is tried with each literal
      // every word the permission table names
      val table = src.substring(src.indexOf("def permission("), src.indexOf("def route("))
      val literals = "x" :: "\"([a-z0-9-]+)\"".r.findAllMatchIn(table).map(_.group(1)).toList.distinct
      val tries = path.foldRight(List(List.empty[String]))((p, acc) => for h <- (if p == "x" then literals else List(p)); t <- acc yield h :: t)
      assert(tries.exists(p => TargetApi.permission(method, p).nonEmpty), s"$method /${path.mkString("/")} has no permission")

  test("segregation of duties: no role holds a conflicting pair, except the listed dispensations"):
    for (role, perms) <- Roles.permissions if !Roles.dispensations(role); (a, b) <- Roles.conflicting do
      assert(!(perms(a) && perms(b)), s"$role holds both $a and $b")

  test("the controller only reads, and the platform admin approves no business"):
    assert(Roles.permissions("controller").forall(p => p == Roles.read || p.endsWith(".read")))
    val business = Set(Roles.cashApprove, Roles.refundApprove, Roles.payablesApprove, Roles.treasuryRelease, Roles.policyApprove)
    assert((Roles.permissions("platform_admin") & business).isEmpty)

  test("policy: tightening applies at once, loosening needs a second person"):
    val base = Policy.defaults("USD")
    val stricter = ujson.copy(base).obj; stricter("thresholds")("default") = 0.97
    val looser = ujson.copy(base).obj; looser("thresholds")("default") = 0.80
    assert(Policy.tightens(base, ujson.Obj.from(stricter)))
    assert(!Policy.tightens(base, ujson.Obj.from(looser)))
    val killed = ujson.copy(base).obj; killed("kill_switches")("cash_application") = true
    assert(Policy.tightens(base, ujson.Obj.from(killed)))
    assert(!Policy.tightens(ujson.Obj.from(killed), base))

  test("evaluation gate: Wilson lower bound needs volume, not just a perfect score"):
    assert(EvalGate.wilsonLower(28, 28) < 0.985)   // a perfect small sample is not enough
    assert(EvalGate.wilsonLower(300, 300) >= 0.985)
    assert(EvalGate.wilsonLower(295, 300) < 0.985)
