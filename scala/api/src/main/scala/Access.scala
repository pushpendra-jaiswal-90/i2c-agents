package i2c.server

import Api.HttpError
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest

/** One deployment is one firm's workspace. Companies are scoped within it. */
object Access:
  /** Roles that keys (I2C_KEY / I2C_USERS / I2C_OIDC_USERS) carry; the architecture's roles (Roles.permissions) come
    * with password sign-in and may also be given to keys. */
  val legacyRoles = Set("individual", "manager", "operator", "approver", "treasury", "viewer")
  /** What the workspace roles may do on the routes added for the target architecture. */
  val legacyPermissions: Map[String, Set[String]] = Map(
    "individual" -> (i2c.agents.Roles.permissions("owner") + i2c.agents.Roles.practiceWork),
    "manager" -> (i2c.agents.Roles.permissions("ar_manager") ++ Set(i2c.agents.Roles.platformAdmin, i2c.agents.Roles.creditManage, i2c.agents.Roles.billingRelease)),
    "operator" -> Set("read", "cash.operate", "unapplied.manage", "deductions.work", "collections.work", "memory.suggest", "forecast.read", "billing.release", "books.sync"),
    "approver" -> Set("read", "cash.approve", "refund.approve", "memory.approve", "credit.manage", "policy.approve", "forecast.read"),
    "treasury" -> Set("read", "forecast.read", "refund.approve"),
    "viewer" -> Set("read", "audit.read", "forecast.read"))

  def permissionsOf(role: String): Set[String] =
    legacyPermissions.getOrElse(role, i2c.agents.Roles.permissions.getOrElse(role, Set.empty))

  case class Member(name: String, role: String, companies: Set[String], sessionToken: Option[String] = None,
                    subject: Option[String] = None, email: Option[String] = None, authMethod: String = "key", accountId: Option[String] = None):
    def includes(company: String): Boolean = companies("*") || companies(company)
    def voiceKey(authHeader: String): String = subject match
      case Some(sub) => s"oidc:$sub:${sys.env.getOrElse("I2C_VOICE_TOKEN", "")}"
      case None => accountId.map(id => s"password:$id:${sys.env.getOrElse("I2C_VOICE_TOKEN", "")}").getOrElse(authHeader)
    def permissions: Set[String] = permissionsOf(role)
    def can(permission: String): Boolean = permissions(permission)
    def require(permission: String): Unit =
      if !can(permission) then throw HttpError(403, "permission_required", s"This action needs the $permission permission")
    /** May approve a request this person made themselves: the Owner role (when the tenant allows it), a partner, or the
      * single person of an individual workspace. Recorded as the owner exception wherever it is used. */
    def ownerException(ownerEnabled: Boolean): Boolean = role == "individual" || role == "partner" || (role == "owner" && ownerEnabled)
    def requireCompany(company: String): Unit =
      if !includes(company) then throw HttpError(404, "unknown_tenant", "Company unavailable")
    def requireRole(required: String): Unit =
      if role != "individual" && role != required then
        throw HttpError(403, "role_required", s"This action requires the $required role")
    def createCompany(): Unit =
      requireRole("manager")
      requireCompany("*")
    def check(method: String, path: List[String]): Unit =
      if i2c.agents.Roles.practiceRoles(role) && !path.headOption.exists(Set("practice","voice","people","controls","audit","summary","integrations","secrets","models","evaluation")) then
        throw HttpError(403,"edition_required","This action requires an enterprise role.")
      if method=="POST" && path==List("collections","review") && !Set("individual","owner","partner","manager","ar_manager")(role) then
        throw HttpError(403,"role_required","A collections manager must review this invoice.")
      if path.headOption.contains("voice") && can(i2c.agents.Roles.practiceWork) then return
      TargetApi.permission(method, path) match
        case Some(p) => require(p)
        case None if legacyRoles(role) => legacyCheck(method, path)
        case None => require(TargetApi.legacyRoutePermission(method, path).getOrElse(throw HttpError(403, "forbidden", "Action unavailable")))
    def legacyCheck(method: String, path: List[String]): Unit =
      (method, path) match
        case ("POST", List("invoices" | "receipts" | "bills" | "payments", "originals")) if role == "manager" => ()
        case ("POST", List("invoices" | "receipts" | "bills" | "payments", "originals")) => requireRole("operator")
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

  class Directory(entries: List[(String, Member)], oidc: Option[Oidc.Verifier] = None):
    private val keys = entries.map(_._1)
    require(keys.distinct == keys && keys.forall(k =>
      k.matches("[A-Za-z0-9._~+/=-]{32,}") && !sys.env.get("ADMIN_TOKEN").contains(k)), "Invalid or duplicate access key")
    private val names = entries.map(_._2.name.toLowerCase(java.util.Locale.ROOT))
    require(names.distinct == names && names.forall(n => n == n.trim && n.length >= 2 && n.length <= 80), "Invalid or duplicate identity")
    def authenticate(header: Option[String]): Member =
      header.filter(_.startsWith("Bearer s.")).map(_.drop(9)) match
        case Some(token) =>
          return i2c.agents.Users.session(token).map(u => Member(u.name, u.role, u.tenants, Some(token), authMethod = "password", accountId = Some(u.id)))
            .getOrElse(throw HttpError(401, "unauthorized", "Your session has ended: sign in again"))
        case None => ()
      val token = header.filter(_.startsWith("Bearer ")).map(_.drop(7)).getOrElse("")
      val supplied = token.getBytes(UTF_8)
      entries.collectFirst { case (k, m) if MessageDigest.isEqual(k.getBytes(UTF_8), supplied) => m }
        .orElse {
          oidc.filter(_ => token.count(_ == '.') == 2).map(_.verifyAndMap(token))
        }
        .getOrElse(throw HttpError(401, "unauthorized", "Enter a valid workspace key"))

  def configure(env: Map[String,String], oidcOverride: Option[Oidc.Verifier] = None): Directory =
    val users = env.get("I2C_USERS").filter(_.trim.nonEmpty)
    val key = env.get("I2C_KEY").filter(_.nonEmpty)
    val oidc = oidcOverride.orElse(Oidc.configure(env))
    val passwordsOnly = env.get("I2C_AUTH").contains("password")
    require(Seq(users.isDefined, key.isDefined, passwordsOnly).count(identity) <= 1,
      "Configure at most one of I2C_KEY (individual), I2C_USERS (enterprise keys) or I2C_AUTH=password (named sign-in)")
    require(users.isDefined || key.isDefined || passwordsOnly || oidc.isDefined,
      "Configure I2C_KEY (individual), I2C_USERS (enterprise), I2C_AUTH=password, or I2C_OIDC_ISSUER (OAuth/OIDC)")
    val entries = (users, key) match
      case (None, None) => Nil
      case (None, Some(k)) => List(k -> Member(env.getOrElse("I2C_NAME", "Owner"), "individual", Set("*")))
      case (Some(json), None) => ujson.read(json).arr.toList.map { u =>
        val m = Member(u("name").str, u("role").str, u("companies").arr.map(_.str).toSet)
        require((Set("manager","operator","approver","treasury","viewer")(m.role) || i2c.agents.Roles.permissions.contains(m.role)) && m.companies.nonEmpty && m.companies.forall(c => c == "*" || i2c.api.Validate.tenantId(c)), "Invalid enterprise membership")
        u("key").str -> m
      }
      case _ => Nil
    new Directory(entries, oidc)
  lazy val directory = configure(sys.env)
