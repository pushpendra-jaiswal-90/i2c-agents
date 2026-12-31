package i2c.agents

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import org.bouncycastle.crypto.generators.SCrypt

/** Sign-in with a name and password, next to the workspace keys. Passwords are hashed with scrypt (N=2^15, r=8, p=1)
  * and a random salt; five wrong passwords lock the account for 15 minutes; a session is a random bearer token whose
  * SHA-256 is stored, valid for 12 hours and revocable. */
object Users:
  final case class User(id: String, name: String, role: String, tenants: Set[String], disabled: Boolean, lockedUntil: Option[String], lastLogin: Option[String])

  private val N = 1 << 15; private val R = 8; private val P = 1
  private val hex = java.util.HexFormat.of()

  def hash(password: String): String =
    val salt = new Array[Byte](16); java.security.SecureRandom().nextBytes(salt)
    s"scrypt$$$N$$$R$$$P$$${hex.formatHex(salt)}$$${hex.formatHex(SCrypt.generate(password.getBytes(UTF_8), salt, N, R, P, 32))}"

  def verify(password: String, stored: String): Boolean = stored.split('$') match
    case Array("scrypt", n, r, p, salt, h) =>
      val got = SCrypt.generate(password.getBytes(UTF_8), hex.parseHex(salt), n.toInt, r.toInt, p.toInt, 32)
      MessageDigest.isEqual(got, hex.parseHex(h))
    case _ => false

  def passwordProblems(pw: String): List[String] =
    List(Option.when(pw.length < 12)("at least 12 characters"), Option.when(pw.toLowerCase == pw || pw.toUpperCase == pw)("upper and lower case letters"),
      Option.when(!pw.exists(_.isDigit))("a digit")).flatten

  private def user(r: java.sql.ResultSet) =
    User(r.getString(1), r.getString(2), r.getString(3), r.getArray(4).getArray.asInstanceOf[Array[String]].toSet, r.getBoolean(5), Option(r.getString(6)), Option(r.getString(7)))
  private val cols = "user_id, display_name, role, tenant_scope, disabled, to_char(locked_until,'YYYY-MM-DD HH24:MI'), to_char(last_login_at,'YYYY-MM-DD HH24:MI')"

  def list(tenant: Option[String]): List[User] =
    Platform.migrate()
    Db.use(db => Db.rows(db, s"SELECT $cols FROM app_users WHERE ?::text IS NULL OR ? = ANY(tenant_scope) OR '*' = ANY(tenant_scope) ORDER BY user_id", tenant, tenant)(user))

  def find(id: String): Option[User] =
    Platform.migrate()
    Db.use(db => Db.rows(db, s"SELECT $cols FROM app_users WHERE user_id=?", id.trim.toLowerCase)(user)).headOption

  def create(id: String, name: String, role: String, tenants: Set[String], password: String, by: String): User =
    Platform.migrate()
    val uid = id.trim.toLowerCase
    if !uid.matches("[a-z0-9._-]{3,40}") then throw ToolError("invalid_user", "sign-in names are 3 to 40 letters, digits, dot, dash or underscore")
    if !Roles.all.contains(role) then throw ToolError("invalid_role", s"role must be one of ${Roles.all.mkString(", ")}")
    if tenants.isEmpty then throw ToolError("invalid_scope", "give at least one company, or *")
    val problems = passwordProblems(password)
    if problems.nonEmpty then throw ToolError("weak_password", "the password needs " + problems.mkString(", "))
    Db.use(db => Db.exec(db, "INSERT INTO app_users(user_id, display_name, tenant_scope, role, password_hash, created_by) VALUES (?,?,?::text[],?,?,?)",
      uid, name.trim, "{" + tenants.mkString(",") + "}", role, hash(password), by))
    tenants.foreach(t => Audit.log(if t == "*" then null else t, by, "user.created", uid, ujson.Obj("role" -> role, "tenants" -> ujson.Arr.from(tenants.map(ujson.Str(_))))))
    find(uid).get

  def setRole(id: String, role: String, by: String): User =
    if !Roles.all.contains(role) then throw ToolError("invalid_role", s"role must be one of ${Roles.all.mkString(", ")}")
    val before = find(id).getOrElse(throw ToolError("not_found", s"no user $id"))
    Db.use(db => Db.exec(db, "UPDATE app_users SET role=? WHERE user_id=?", role, before.id))
    before.tenants.foreach(t => Audit.log(if t == "*" then null else t, by, "user.role_changed", before.id, ujson.Obj(), Some(ujson.Str(before.role)), Some(ujson.Str(role))))
    find(id).get

  def setDisabled(id: String, disabled: Boolean, by: String): User =
    val before = find(id).getOrElse(throw ToolError("not_found", s"no user $id"))
    Db.use { db =>
      Db.exec(db, "UPDATE app_users SET disabled=? WHERE user_id=?", disabled, before.id)
      if disabled then Db.exec(db, "UPDATE app_sessions SET revoked=true WHERE user_id=?", before.id)
    }
    before.tenants.foreach(t => Audit.log(if t == "*" then null else t, by, if disabled then "user.disabled" else "user.enabled", before.id))
    find(id).get

  def setPassword(id: String, password: String, by: String): Unit =
    val problems = passwordProblems(password)
    if problems.nonEmpty then throw ToolError("weak_password", "the password needs " + problems.mkString(", "))
    val u = find(id).getOrElse(throw ToolError("not_found", s"no user $id"))
    Db.use { db =>
      Db.exec(db, "UPDATE app_users SET password_hash=?, failed_logins=0, locked_until=NULL WHERE user_id=?", hash(password), u.id)
      Db.exec(db, "UPDATE app_sessions SET revoked=true WHERE user_id=?", u.id)
    }
    u.tenants.foreach(t => Audit.log(if t == "*" then null else t, by, "user.password_reset", u.id))

  sealed trait Login
  final case class Ok(token: String, user: User) extends Login
  final case class Refused(reason: String) extends Login

  /** Same answer for an unknown name and a wrong password, so names cannot be probed. */
  def login(id: String, password: String): Login =
    Platform.migrate()
    val uid = id.trim.toLowerCase
    val row = Db.use(db => Db.rows(db, "SELECT password_hash, disabled, locked_until > now(), failed_logins FROM app_users WHERE user_id=?", uid)(r =>
      (r.getString(1), r.getBoolean(2), r.getBoolean(3), r.getInt(4)))).headOption
    row match
      case None =>
        verify(password, hash("timing-equaliser-0A")) // spend the same time as a real check
        Refused("invalid")
      case Some((_, true, _, _)) => Refused("invalid")
      case Some((_, _, true, _)) => Refused("locked")
      case Some((stored, _, _, failures)) =>
        if verify(password, stored) then
          val token = Platform.randomToken()
          Db.use { db =>
            Db.exec(db, "UPDATE app_users SET failed_logins=0, locked_until=NULL, last_login_at=now() WHERE user_id=?", uid)
            Db.exec(db, "INSERT INTO app_sessions(token_hash, user_id, expires_at) VALUES (?,?, now() + interval '12 hours')", Platform.sha256(token), uid)
          }
          Ok(token, find(uid).get)
        else
          Db.use(db => Db.exec(db,
            "UPDATE app_users SET failed_logins = failed_logins + 1, locked_until = CASE WHEN failed_logins + 1 >= 5 THEN now() + interval '15 minutes' ELSE locked_until END WHERE user_id=?", uid))
          Refused(if failures + 1 >= 5 then "locked" else "invalid")

  /** Users who sign in through the company's identity provider have no password here ("!" never verifies). */
  val NoPassword = "!"

  private def newSession(uid: String): String =
    val token = Platform.randomToken()
    Db.use { db =>
      Db.exec(db, "UPDATE app_users SET failed_logins=0, last_login_at=now() WHERE user_id=?", uid)
      Db.exec(db, "INSERT INTO app_sessions(token_hash, user_id, expires_at) VALUES (?,?, now() + interval '12 hours')", Platform.sha256(token), uid)
    }
    token

  private def freeId(email: String): String =
    val base = email.takeWhile(_ != '@').toLowerCase.replaceAll("[^a-z0-9._-]", ".").take(30).stripPrefix(".").padTo(3, 'x')
    Iterator.from(0).map(i => if i == 0 then base else s"$base-$i").find(id => find(id).isEmpty).get

  /** Single sign-on: the identity provider vouched for (issuer, subject). The provider is the source of truth for the
    * person's name, role and companies, so they are refreshed at every sign-in; a disabled person stays out. A person
    * provisioned earlier by SCIM (same email) is linked on first sign-in. */
  def externalLogin(issuer: String, subject: String, email: Option[String], name: String, role: String, tenants: Set[String]): Login =
    Platform.migrate()
    if !Roles.all.contains(role) then return Refused("no_role")
    if tenants.isEmpty then return Refused("no_company")
    val existing = Db.use(db => Db.rows(db, "SELECT user_id FROM app_users WHERE external_issuer=? AND external_subject=?", issuer, subject)(_.getString(1))).headOption
      .orElse(email.flatMap(e => Db.use(db => Db.rows(db, "SELECT user_id FROM app_users WHERE lower(email)=lower(?) AND external_subject IS NULL", e)(_.getString(1))).headOption))
    val uid = existing match
      case Some(id) =>
        val before = find(id).get
        if before.disabled then return Refused("invalid")
        Db.use(db => Db.exec(db, "UPDATE app_users SET display_name=?, role=?, tenant_scope=?::text[], email=coalesce(?, email), external_issuer=?, external_subject=? WHERE user_id=?",
          name, role, "{" + tenants.mkString(",") + "}", email.orNull, issuer, subject, id))
        if before.role != role || before.tenants != tenants then
          tenants.foreach(t => Audit.log(if t == "*" then null else t, s"sso:$issuer", "user.updated_from_idp", id, ujson.Obj(),
            Some(ujson.Obj("role" -> before.role, "tenants" -> ujson.Arr.from(before.tenants.map(ujson.Str(_))))),
            Some(ujson.Obj("role" -> role, "tenants" -> ujson.Arr.from(tenants.map(ujson.Str(_)))))))
        id
      case None =>
        val id = freeId(email.getOrElse(subject))
        Db.use(db => Db.exec(db, """INSERT INTO app_users(user_id, display_name, tenant_scope, role, password_hash, created_by, email, external_issuer, external_subject)
                                    VALUES (?,?,?::text[],?,?,?,?,?,?)""", id, name, "{" + tenants.mkString(",") + "}", role, NoPassword, s"sso:$issuer", email.orNull, issuer, subject))
        tenants.foreach(t => Audit.log(if t == "*" then null else t, s"sso:$issuer", "user.created", id, ujson.Obj("role" -> role, "via" -> "sso")))
        id
    Ok(newSession(uid), find(uid).get)

  // ---------- SCIM provisioning ----------
  final case class ScimUser(scimId: String, userId: String, email: Option[String], name: String, role: String, tenants: Set[String], active: Boolean,
                            externalId: Option[String])
  private val scimCols = "scim_id, user_id, email, display_name, role, tenant_scope, NOT disabled, scim_external_id"
  private def scimUser(r: java.sql.ResultSet) = ScimUser(r.getString(1), r.getString(2), Option(r.getString(3)), r.getString(4), r.getString(5),
    r.getArray(6).getArray.asInstanceOf[Array[String]].toSet, r.getBoolean(7), Option(r.getString(8)))

  def scimList(filterEmail: Option[String]): List[ScimUser] =
    Platform.migrate()
    Db.use(db => Db.rows(db, s"SELECT $scimCols FROM app_users WHERE scim_id IS NOT NULL AND (?::text IS NULL OR lower(email)=lower(?)) ORDER BY user_id",
      filterEmail.orNull, filterEmail.orNull)(scimUser))
  def scimGet(scimId: String): Option[ScimUser] =
    Db.use(db => Db.rows(db, s"SELECT $scimCols FROM app_users WHERE scim_id=?", scimId)(scimUser)).headOption

  def scimCreate(email: String, name: String, role: String, tenants: Set[String], active: Boolean, externalId: Option[String]): ScimUser =
    Platform.migrate()
    if !Roles.all.contains(role) then throw ToolError("invalid_role", s"role must be one of ${Roles.all.mkString(", ")}")
    if tenants.isEmpty then throw ToolError("invalid_scope", "give at least one company")
    val linked = Db.use(db => Db.rows(db, "SELECT user_id FROM app_users WHERE lower(email)=lower(?)", email)(_.getString(1))).headOption
    if linked.exists(id => scimList(Some(email)).exists(_.userId == id)) then throw ToolError("uniqueness", s"$email is already provisioned")
    val scimId = java.util.UUID.randomUUID().toString
    linked match
      case Some(id) => Db.use(db => Db.exec(db, "UPDATE app_users SET scim_id=?, scim_external_id=? WHERE user_id=?", scimId, externalId.orNull, id))
      case None =>
        Db.use(db => Db.exec(db, """INSERT INTO app_users(user_id, display_name, tenant_scope, role, password_hash, created_by, email, disabled, scim_id, scim_external_id)
                                    VALUES (?,?,?::text[],?,?,?,?,?,?,?)""",
          freeId(email), name, "{" + tenants.mkString(",") + "}", role, NoPassword, "scim", email, !active, scimId, externalId.orNull))
    val u = scimGet(scimId).get
    tenants.foreach(t => Audit.log(if t == "*" then null else t, "scim", "user.provisioned", u.userId, ujson.Obj("role" -> role)))
    u

  def scimReplace(scimId: String, name: String, role: String, tenants: Set[String], active: Boolean): ScimUser =
    val before = scimGet(scimId).getOrElse(throw ToolError("not_found", scimId))
    if !Roles.all.contains(role) then throw ToolError("invalid_role", s"role must be one of ${Roles.all.mkString(", ")}")
    Db.use { db =>
      Db.exec(db, "UPDATE app_users SET display_name=?, role=?, tenant_scope=?::text[], disabled=? WHERE scim_id=?", name, role, "{" + tenants.mkString(",") + "}", !active, scimId)
      if !active then Db.exec(db, "UPDATE app_sessions SET revoked=true WHERE user_id=?", before.userId) // deprovisioning ends sessions now
    }
    (before.tenants ++ tenants).foreach(t => Audit.log(if t == "*" then null else t, "scim", if before.active && !active then "user.deprovisioned" else "user.updated_by_scim",
      before.userId, ujson.Obj(), Some(ujson.Obj("role" -> before.role, "active" -> before.active)), Some(ujson.Obj("role" -> role, "active" -> active))))
    scimGet(scimId).get

  def session(token: String): Option[User] =
    Platform.migrate()
    Db.use(db => Db.rows(db,
      "SELECT u.user_id, u.display_name, u.role, u.tenant_scope, u.disabled, to_char(u.locked_until,'YYYY-MM-DD HH24:MI'), to_char(u.last_login_at,'YYYY-MM-DD HH24:MI') FROM app_sessions s JOIN app_users u USING (user_id) WHERE s.token_hash=? AND NOT s.revoked AND s.expires_at > now() AND NOT u.disabled",
      Platform.sha256(token))(user)).headOption

  def logout(token: String): Unit = Db.use(db => Db.exec(db, "UPDATE app_sessions SET revoked=true WHERE token_hash=?", Platform.sha256(token)))

/** Roles from the architecture's actors-and-authority table, plus the workspace roles keys already use. Each role is a
  * set of permissions; a route names the permission it needs. `owner` holds everything and may approve its own
  * maker-checker requests: the one recorded exception to segregation of duties. */
object Roles:
  // permissions
  val read = "read"
  val cashOperate = "cash.operate"            // run cash application, confirm suggested matches, upload bank files
  val cashApprove = "cash.approve"            // approve held postings within the ceiling
  val unappliedManage = "unapplied.manage"    // re-apply on-account cash, request a refund
  val refundApprove = "refund.approve"
  val deductionsWork = "deductions.work"
  val collectionsWork = "collections.work"
  val creditManage = "credit.manage"
  val billingRelease = "billing.release"
  val memorySuggest = "memory.suggest"
  val memoryApprove = "memory.approve"
  val policyPropose = "policy.propose"
  val policyApprove = "policy.approve"
  val evaluationRun = "evaluation.run"
  val platformAdmin = "platform.admin"        // users, connectors, webhooks, secrets
  val auditRead = "audit.read"
  val forecastRead = "forecast.read"
  val payablesOperate = "payables.operate"
  val payablesApprove = "payables.approve"
  val treasuryRelease = "treasury.release"
  val setupManage = "setup.manage"
  val practiceWork = "practice.work"
  val practiceWriteOff = "practice.write_off"
  val booksSync = "books.sync"                // read the company's books (Tally, MCSCA) and reconcile them with AR and AP
  val booksPost = "books.post"                // send receipt and payment vouchers to the books

  val permissions: Map[String, Set[String]] = Map(
    // enterprise roles (architecture, Phase B)
    "cash_analyst" -> Set(read, cashOperate, cashApprove, unappliedManage, memorySuggest, forecastRead, booksSync),
    "deductions_analyst" -> Set(read, deductionsWork, memorySuggest),
    "collector" -> Set(read, collectionsWork, memorySuggest, forecastRead),
    "credit_manager" -> Set(read, creditManage, memorySuggest, forecastRead),
    "billing_specialist" -> Set(read, billingRelease),
    "ar_manager" -> Set(read, cashOperate, cashApprove, unappliedManage, refundApprove, deductionsWork, collectionsWork, memorySuggest, memoryApprove,
      policyPropose, policyApprove, auditRead, forecastRead, booksSync, booksPost),
    "controller" -> Set(read, auditRead, forecastRead),
    "ai_engineer" -> Set(read, evaluationRun, policyPropose, auditRead),
    "platform_admin" -> Set(platformAdmin, auditRead),
    "owner" -> Set(read, cashOperate, cashApprove, unappliedManage, refundApprove, deductionsWork, collectionsWork, creditManage, billingRelease,
      memorySuggest, memoryApprove, policyPropose, policyApprove, evaluationRun, platformAdmin, auditRead, forecastRead, payablesOperate,
      payablesApprove, treasuryRelease, setupManage, booksSync, booksPost),
    // practice edition
    "partner" -> Set(read, practiceWork, practiceWriteOff, policyPropose, policyApprove, auditRead, platformAdmin),
    "accounts_executive" -> Set(read, practiceWork))

  val all: List[String] = permissions.keys.toList.sorted
  val practiceRoles = Set("partner", "accounts_executive")

  /** Ceiling key in the tenant policy for a role's approvals, if it has one. */
  def ceilingKey(role: String, permission: String): Option[String] = (role, permission) match
    case ("cash_analyst", `cashApprove`) => Some("cash_analyst_post")
    case ("deductions_analyst", `deductionsWork`) => Some("deductions_write_off")
    case ("credit_manager", `creditManage`) => Some("credit_raise")
    case ("ar_manager", `refundApprove`) => Some("refund_approve")
    case _ => None

  /** Pairs no single role may hold, except owner and partner (the listed dispensations). */
  val conflicting: List[(String, String)] = List(
    evaluationRun -> policyApprove,      // the AI engineer cannot approve its own threshold changes
    platformAdmin -> cashApprove,        // admins configure, they do not approve business
    platformAdmin -> refundApprove,
    billingRelease -> cashApprove,
    creditManage -> cashApprove)
  val dispensations = Set("owner", "partner")
