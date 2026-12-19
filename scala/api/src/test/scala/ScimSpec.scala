package i2c.server

/** SCIM provisioning as an identity provider drives it: create, find by userName, change role, deactivate (which ends
  * sessions), delete. Needs Postgres. */
class ScimSpec extends munit.FunSuite:
  val base = "/api/scim/v2"
  def call(m: String, path: String, body: String = "", q: Map[String, String] = Map.empty) =
    val (st, b) = Scim.route(m, path.split('/').toList.filter(_.nonEmpty), body, q, base)
    (st, if b.isEmpty then ujson.Null else ujson.read(b))

  test("provision, change, deprovision"):
    assume(scala.util.Try(i2c.agents.Db.use(_.isValid(2))).getOrElse(false), "no database")
    val email = s"scim-${java.util.UUID.randomUUID().toString.take(6)}@acme.example"
    val (st, created) = call("POST", "Users", ujson.Obj("schemas" -> ujson.Arr(Scim.UserSchema, Scim.Ext), "userName" -> email, "externalId" -> "ext-1",
      "name" -> ujson.Obj("givenName" -> "Meera", "familyName" -> "Shah"), "roles" -> ujson.Arr(ujson.Obj("value" -> "collector")),
      Scim.Ext -> ujson.Obj("tenants" -> ujson.Arr("acme-in")), "active" -> true).render())
    assertEquals(st, 201)
    val id = created("id").str
    assertEquals(created("displayName").str, "Meera Shah")
    // duplicate userName
    assertEquals(call("POST", "Users", ujson.Obj("userName" -> email, "roles" -> ujson.Arr("collector"), Scim.Ext -> ujson.Obj("tenants" -> ujson.Arr("acme-in"))).render())._1, 409)
    // the provider looks the person up by userName
    val (_, found) = call("GET", "Users", q = Map("filter" -> s"""userName eq "$email""""))
    assertEquals(found("totalResults").num.toInt, 1)
    // role change by PATCH (Okta style, with a path)
    val (_, patched) = call("PATCH", s"Users/$id", ujson.Obj("schemas" -> ujson.Arr("urn:ietf:params:scim:api:messages:2.0:PatchOp"),
      "Operations" -> ujson.Arr(ujson.Obj("op" -> "replace", "path" -> "roles", "value" -> ujson.Arr(ujson.Obj("value" -> "credit_manager"))))).render())
    assertEquals(patched("roles")(0)("value").str, "credit_manager")
    // a role that does not exist is refused
    assertEquals(call("PATCH", s"Users/$id", ujson.Obj("schemas" -> ujson.Arr("urn:ietf:params:scim:api:messages:2.0:PatchOp"),
      "Operations" -> ujson.Arr(ujson.Obj("op" -> "replace", "path" -> "roles", "value" -> ujson.Arr(ujson.Obj("value" -> "god"))))).render())._1, 400)
    // the person signs in through SSO and is linked by email
    val login = i2c.agents.Users.externalLogin("https://idp.example", "sub-" + id.take(6), Some(email), "Meera Shah", "credit_manager", Set("acme-in"))
    val token = login match
      case i2c.agents.Users.Ok(t, _) => t
      case other => fail(s"refused: $other")
    // deactivation (Entra ID style, no path) ends the session at once
    val (_, off) = call("PATCH", s"Users/$id", ujson.Obj("schemas" -> ujson.Arr("urn:ietf:params:scim:api:messages:2.0:PatchOp"),
      "Operations" -> ujson.Arr(ujson.Obj("op" -> "Replace", "value" -> ujson.Obj("active" -> "False")))).render())
    assertEquals(off("active").bool, false)
    assert(i2c.agents.Users.session(token).isEmpty)
    // and SSO no longer lets them in
    assert(i2c.agents.Users.externalLogin("https://idp.example", "sub-" + id.take(6), Some(email), "Meera Shah", "credit_manager", Set("acme-in")).isInstanceOf[i2c.agents.Users.Refused])
    assertEquals(call("DELETE", s"Users/$id")._1, 204)
