package i2c.server

import Api.HttpError
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest

/** One deployment is one firm's workspace. Companies are scoped within it. */
object Access:
  case class Member(name: String, role: String, companies: Set[String]):
    def includes(company: String): Boolean = companies("*") || companies(company)
    def requireCompany(company: String): Unit =
      if !includes(company) then throw HttpError(404, "unknown_tenant", "Company unavailable")
    def requireRole(required: String): Unit =
      if role != "individual" && role != required then
        throw HttpError(403, "role_required", s"This action requires the $required role")
    def createCompany(): Unit =
      requireRole("manager")
      requireCompany("*")
    def check(method: String, path: List[String]): Unit =
      (method, path) match
        case ("POST", List("collections", "review")) => requireRole("manager")
        case ("GET", List("voice")) | ("POST", List("voice", "enroll" | "preview" | "delete")) => requireRole("operator")
        case ("GET", _) | ("POST", List("templates", _, "preview") | List("check-order")) => ()
        case ("POST", List("collections", "prepare" | "contact" | "email" | "confirm" | "revoke")) => requireRole("operator")
        case ("POST", List("market", "services") | List("market", "services", _, "remove")) => requireRole("manager")
        case ("POST", List("market", "services", _, "save" | "unsave")) => requireRole("operator")
        case ("POST", List("market") | List("market", _, "invite" | "withdraw")) => requireRole("operator")
        case ("POST", List("market", _, "select", _)) => requireRole("approver")
        case ("POST", List("risk", "score")) if role == "manager" => ()
        case ("POST", List("cases" | "runs", _, "approve") | List("orders", _, "override")) => requireRole("approver")
        case ("POST", List("runs", "release") | List("cash", "resume")) => requireRole("treasury")
        case ("POST", List("cash", "run") | List("cases", _, "confirm") | List("bank-files") |
              List("runs", "propose" | "match-debits") | List("risk", "score" | "orders")) => requireRole("operator")
        case ("PUT", List("templates", _) | List("intake", "settings")) => requireRole("manager")
        case ("POST", List("bank-accounts" | "import") | List("intake", "channels", _, "secret")) => requireRole("manager")
        // payment requests, settlement and routes. A route check only reads; clearing compliance needs an approver.
        case ("POST", List("routes")) => ()
        case ("POST", List("requests") | List("requests", _, "cancel")) => requireRole("operator")
        case ("POST", List("requests", _, "clear") | List("routes", "clear")) => requireRole("approver")
        case ("POST", List("settle")) => requireRole("treasury")
        case ("POST", List("requests", _, "simulate")) if sys.env.get("I2C_DEMO").contains("true") => requireRole("operator")
        case ("POST", List("runs", "simulate-bank")) if sys.env.get("I2C_DEMO").contains("true") => requireRole("treasury")
        case _ => throw HttpError(403, "forbidden", "Action unavailable")

  class Directory(entries: List[(String, Member)]):
    private val keys = entries.map(_._1)
    require(keys.nonEmpty && keys.distinct == keys && keys.forall(k =>
      k.matches("[A-Za-z0-9._~+/=-]{32,}") && !sys.env.get("ADMIN_TOKEN").contains(k)), "Invalid or duplicate access key")
    private val names = entries.map(_._2.name.toLowerCase(java.util.Locale.ROOT))
    require(names.distinct == names && names.forall(n => n == n.trim && n.length >= 2 && n.length <= 80), "Invalid or duplicate identity")
    def authenticate(header: Option[String]): Member =
      val supplied = header.filter(_.startsWith("Bearer ")).map(_.drop(7)).getOrElse("").getBytes(UTF_8)
      entries.collectFirst { case (k,m) if MessageDigest.isEqual(k.getBytes(UTF_8), supplied) => m }
        .getOrElse(throw HttpError(401, "unauthorized", "Enter a valid workspace key"))

  def configure(env: Map[String,String]): Directory =
    val users = env.get("I2C_USERS").filter(_.trim.nonEmpty)
    val key = env.get("I2C_KEY").filter(_.nonEmpty)
    require(users.isDefined != key.isDefined, "Configure exactly one of I2C_KEY (individual) or I2C_USERS (enterprise)")
    new Directory(users match
      case None => List(key.get -> Member(env.getOrElse("I2C_NAME", "Owner"), "individual", Set("*")))
      case Some(json) => ujson.read(json).arr.toList.map { u =>
        val m = Member(u("name").str, u("role").str, u("companies").arr.map(_.str).toSet)
        require(Set("manager","operator","approver","treasury","viewer")(m.role) && m.companies.nonEmpty && m.companies.forall(c => c == "*" || i2c.api.Validate.tenantId(c)), "Invalid enterprise membership")
        u("key").str -> m
      })
  lazy val directory = configure(sys.env)
