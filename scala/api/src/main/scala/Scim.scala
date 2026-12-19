package i2c.server

import i2c.agents.{Secrets, Users}
import Api.HttpError
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest

/** SCIM 2.0 provisioning (RFC 7643/7644), so the company's directory creates, changes and removes i2c people:
  * /api/scim/v2/Users with list (filter `userName eq "..."`), create, read, replace, patch and delete (which disables
  * the person and ends their sessions; history stays). The role is the first entry of `roles`; companies are in the
  * extension below. Authenticated by a bearer token from SCIM_TOKEN or the secret "scim.token". */
object Scim:
  val UserSchema = "urn:ietf:params:scim:schemas:core:2.0:User"
  val Ext = "urn:ietf:params:scim:schemas:extension:i2c:2.0:User"
  private val ListSchema = "urn:ietf:params:scim:api:messages:2.0:ListResponse"
  private val ErrorSchema = "urn:ietf:params:scim:api:messages:2.0:Error"
  private val PatchSchema = "urn:ietf:params:scim:api:messages:2.0:PatchOp"

  private def token: Option[String] = Secrets.resolve("*", "scim.token", "SCIM_TOKEN", "scim").filter(_.length >= 32)

  def authorize(header: Option[String]): Unit =
    val expected = token.getOrElse(throw HttpError(404, "not_found", "SCIM is not enabled"))
    val presented = header.filter(_.startsWith("Bearer ")).map(_.drop(7)).getOrElse("")
    if !MessageDigest.isEqual(presented.getBytes(UTF_8), expected.getBytes(UTF_8)) then throw HttpError(401, "unauthorized", "SCIM token required")

  private def error(status: Int, detail: String, scimType: Option[String] = None) =
    (status, ujson.Obj("schemas" -> ujson.Arr(ErrorSchema), "status" -> status.toString, "detail" -> detail,
      "scimType" -> scimType.map(ujson.Str(_)).getOrElse(ujson.Null)).render())

  def json(u: Users.ScimUser, base: String): ujson.Obj = ujson.Obj(
    "schemas" -> ujson.Arr(UserSchema, Ext), "id" -> u.scimId, "externalId" -> u.externalId.map(ujson.Str(_)).getOrElse(ujson.Null),
    "userName" -> u.email.getOrElse(u.userId), "displayName" -> u.name, "name" -> ujson.Obj("formatted" -> u.name),
    "emails" -> ujson.Arr.from(u.email.map(e => ujson.Obj("value" -> e, "primary" -> true, "type" -> "work"))),
    "active" -> u.active, "roles" -> ujson.Arr(ujson.Obj("value" -> u.role, "primary" -> true)),
    Ext -> ujson.Obj("tenants" -> ujson.Arr.from(u.tenants.toList.sorted.map(ujson.Str(_))), "signIn" -> u.userId),
    "meta" -> ujson.Obj("resourceType" -> "User", "location" -> s"$base/Users/${u.scimId}"))

  private final case class Fields(email: String, name: String, role: String, tenants: Set[String], active: Boolean, externalId: Option[String])
  private def fields(j: ujson.Value, fallback: Option[Users.ScimUser] = None): Fields =
    val o = j.obj
    val email = o.get("userName").flatMap(_.strOpt).orElse(o.get("emails").flatMap(_.arrOpt).flatMap(_.headOption).flatMap(_.obj.get("value")).flatMap(_.strOpt))
      .orElse(fallback.flatMap(_.email)).getOrElse(throw HttpError(400, "invalidValue", "userName is required"))
    val name = o.get("displayName").flatMap(_.strOpt).orElse(o.get("name").flatMap(_.obj.get("formatted")).flatMap(_.strOpt))
      .orElse(o.get("name").map(n => Seq("givenName", "familyName").flatMap(k => n.obj.get(k).flatMap(_.strOpt)).mkString(" ")).filter(_.nonEmpty))
      .orElse(fallback.map(_.name)).getOrElse(email)
    val role = o.get("roles").flatMap(_.arrOpt).flatMap(_.headOption).flatMap(r => r.strOpt.orElse(r.obj.get("value").flatMap(_.strOpt)))
      .orElse(fallback.map(_.role)).getOrElse(throw HttpError(400, "invalidValue", "roles[0].value is required (an i2c role)"))
    val tenants = o.get(Ext).flatMap(_.obj.get("tenants")).flatMap(_.arrOpt).map(_.map(_.str).toSet).orElse(fallback.map(_.tenants))
      .getOrElse(throw HttpError(400, "invalidValue", s"$Ext.tenants is required"))
    Fields(email, name, role, tenants, o.get("active").flatMap(_.boolOpt).orElse(fallback.map(_.active)).getOrElse(true),
      o.get("externalId").flatMap(_.strOpt).orElse(fallback.flatMap(_.externalId)))

  def route(method: String, rest: List[String], body: => String, q: Map[String, String], base: String): (Int, String) =
    try route0(method, rest, body, q, base)
    catch
      case e: HttpError => error(e.status, e.message, Some(e.code))
      case e: i2c.agents.ToolError if e.code == "uniqueness" => error(409, e.message, Some("uniqueness"))
      case e: i2c.agents.ToolError => error(400, e.message, Some("invalidValue"))

  private def route0(method: String, rest: List[String], body: => String, q: Map[String, String], base: String): (Int, String) = (method, rest) match
    case ("GET", List("ServiceProviderConfig")) =>
      (200, ujson.Obj("schemas" -> ujson.Arr("urn:ietf:params:scim:schemas:core:2.0:ServiceProviderConfig"),
        "patch" -> ujson.Obj("supported" -> true), "bulk" -> ujson.Obj("supported" -> false, "maxOperations" -> 0, "maxPayloadSize" -> 0),
        "filter" -> ujson.Obj("supported" -> true, "maxResults" -> 200), "changePassword" -> ujson.Obj("supported" -> false),
        "sort" -> ujson.Obj("supported" -> false), "etag" -> ujson.Obj("supported" -> false),
        "authenticationSchemes" -> ujson.Arr(ujson.Obj("type" -> "oauthbearertoken", "name" -> "Bearer token", "description" -> "SCIM_TOKEN"))).render())
    case ("GET", List("Users")) =>
      val Filter = """(?i)\s*userName\s+eq\s+"([^"]+)"\s*""".r
      val email = q.get("filter").map {
        case Filter(v) => v
        case f => throw HttpError(400, "invalidFilter", s"only userName eq \"...\" is supported, not $f")
      }
      val all = Users.scimList(email)
      val start = q.get("startIndex").flatMap(_.toIntOption).getOrElse(1).max(1)
      val count = q.get("count").flatMap(_.toIntOption).getOrElse(100).min(200).max(0)
      val page = all.slice(start - 1, start - 1 + count)
      (200, ujson.Obj("schemas" -> ujson.Arr(ListSchema), "totalResults" -> all.size, "startIndex" -> start, "itemsPerPage" -> page.size,
        "Resources" -> ujson.Arr.from(page.map(json(_, base)))).render())
    case ("POST", List("Users")) =>
      val f = fields(ujson.read(body))
      (201, json(Users.scimCreate(f.email, f.name, f.role, f.tenants, f.active, f.externalId), base).render())
    case ("GET", List("Users", id)) =>
      Users.scimGet(id).map(u => (200, json(u, base).render())).getOrElse(error(404, s"no user $id"))
    case ("PUT", List("Users", id)) =>
      val before = Users.scimGet(id).getOrElse(throw HttpError(404, "notFound", s"no user $id"))
      val f = fields(ujson.read(body), Some(before))
      (200, json(Users.scimReplace(id, f.name, f.role, f.tenants, f.active), base).render())
    case ("PATCH", List("Users", id)) =>
      val before = Users.scimGet(id).getOrElse(throw HttpError(404, "notFound", s"no user $id"))
      val p = ujson.read(body)
      if !p.obj.get("schemas").flatMap(_.arrOpt).exists(_.exists(_.strOpt.contains(PatchSchema))) then throw HttpError(400, "invalidSyntax", "PatchOp schema required")
      // apply replace/add operations on the attributes we keep (active, displayName, roles, tenants)
      val cur = json(before, base)
      for op <- p("Operations").arr do
        val kind = op("op").str.toLowerCase
        if kind == "remove" then throw HttpError(400, "mutability", "remove is not supported; set active to false")
        op.obj.get("path").flatMap(_.strOpt) match
          case Some(path) => cur(if path == "roles" || path.startsWith("roles") then "roles" else if path.startsWith(Ext) then Ext else path) =
            if path.startsWith(Ext + ":tenants") then ujson.Obj("tenants" -> op("value")) else if path == "roles" && op("value").arrOpt.isEmpty then ujson.Arr(op("value")) else op("value")
          case None => op("value").obj.foreach((k, v) => cur(k) = v) // Entra ID sends {"op":"Replace","value":{"active":false}}
      val active = cur("active") match
        case ujson.Bool(b) => b
        case ujson.Str(s) => s.equalsIgnoreCase("true")
        case _ => before.active
      cur("active") = active
      val f = fields(cur, Some(before))
      (200, json(Users.scimReplace(id, f.name, f.role, f.tenants, f.active), base).render())
    case ("DELETE", List("Users", id)) =>
      val before = Users.scimGet(id).getOrElse(throw HttpError(404, "notFound", s"no user $id"))
      Users.scimReplace(id, before.name, before.role, before.tenants, active = false)
      (204, "")
    case _ => error(404, s"$method ${rest.mkString("/")} is not a SCIM resource here")
