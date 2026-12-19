package i2c.server

import com.nimbusds.jose.{JWSAlgorithm, JWSHeader}
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.{JWKSet, RSAKey}
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jose.jwk.source.ImmutableJWKSet
import com.nimbusds.jose.proc.SecurityContext
import com.nimbusds.jwt.{JWTClaimsSet, SignedJWT}
import com.sun.net.httpserver.HttpServer
import java.net.{InetSocketAddress, URI, URLDecoder}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import scala.jdk.CollectionConverters.*

/** Single sign-on against a local OpenID Connect provider: a small in-process identity provider with its own RSA key,
  * discovery document, JWKS and token endpoint that checks the PKCE verifier, the way Entra ID or Okta would. */
class SsoSpec extends munit.FunSuite:
  val key: RSAKey = RSAKeyGenerator(2048).keyID("k1").generate()
  val otherKey: RSAKey = RSAKeyGenerator(2048).keyID("k1").generate() // same kid, different key: a forgery
  val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
  def issuer = s"http://127.0.0.1:${server.getAddress.getPort}"
  // code -> (code challenge, claims to put in the ID token)
  val codes = ConcurrentHashMap[String, (String, JWTClaimsSet.Builder)]()

  def sign(claims: JWTClaimsSet, k: RSAKey = key): String =
    val jwt = SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).keyID(k.getKeyID).build(), claims)
    jwt.sign(RSASSASigner(k)); jwt.serialize()

  override def beforeAll(): Unit =
    def reply(ex: com.sun.net.httpserver.HttpExchange, status: Int, body: String) =
      ex.getResponseHeaders.add("Content-Type", "application/json"); ex.sendResponseHeaders(status, body.length); ex.getResponseBody.write(body.getBytes(UTF_8)); ex.close()
    server.createContext("/.well-known/openid-configuration", ex => reply(ex, 200, ujson.Obj("issuer" -> issuer,
      "authorization_endpoint" -> s"$issuer/authorize", "token_endpoint" -> s"$issuer/token", "jwks_uri" -> s"$issuer/jwks").render()))
    server.createContext("/jwks", ex => reply(ex, 200, JWKSet(key.toPublicJWK).toString))
    server.createContext("/token", ex => {
      val form = String(ex.getRequestBody.readAllBytes(), UTF_8).split('&').map(_.split("=", 2)).map(a => a(0) -> URLDecoder.decode(a(1), UTF_8)).toMap
      Option(codes.remove(form("code"))) match
        case Some((challenge, claims)) if Sso.challenge(form("code_verifier")) == challenge =>
          reply(ex, 200, ujson.Obj("id_token" -> sign(claims.issuer(issuer).build()), "token_type" -> "Bearer").render())
        case _ => reply(ex, 400, """{"error":"invalid_grant"}""")
    })
    server.start()
  override def afterAll(): Unit = server.stop(0)

  def settings = Sso.settings(Map("OIDC_ISSUER" -> issuer, "OIDC_CLIENT_ID" -> "i2c-console", "OIDC_REDIRECT_URI" -> "http://localhost:3000/api/sso/callback",
    "OIDC_ROLE_MAP" -> """{"grp-cash":"cash_analyst","grp-ar-mgr":"ar_manager"}""", "OIDC_DEFAULT_TENANTS" -> "acme-us")).get
  def claims(nonce: String, aud: String = "i2c-console", exp: Long = 300) = JWTClaimsSet.Builder().subject("00u-ravi").audience(aud)
    .issueTime(Date()).expirationTime(Date(System.currentTimeMillis() + exp * 1000)).claim("nonce", nonce)
    .claim("email", "ravi@acme.example").claim("name", "Ravi Kumar").claim("groups", java.util.List.of("grp-cash", "everyone"))
  val jwks = ImmutableJWKSet[SecurityContext](JWKSet(key.toPublicJWK))

  test("a good ID token verifies and maps to a role"):
    val c = Sso.verify(settings, jwks, sign(claims("n1").issuer(issuer).build()), "n1")
    val who = Sso.identity(settings, c)
    assertEquals((who.role, who.tenants, who.email), ("cash_analyst", Set("acme-us"), Some("ravi@acme.example")))

  test("tokens that must be refused"):
    def refused(token: String, nonce: String = "n1") =
      intercept[Api.HttpError](Sso.verify(settings, jwks, token, nonce)).code
    assertEquals(refused(sign(claims("n1").issuer(issuer).build()), nonce = "other"), "sso_rejected")      // replayed into another sign-in
    assertEquals(refused(sign(claims("n1", aud = "another-app").issuer(issuer).build())), "sso_rejected") // issued to another app
    assertEquals(refused(sign(claims("n1", exp = -600).issuer(issuer).build())), "sso_rejected")          // expired
    assertEquals(refused(sign(claims("n1").issuer("https://evil.example").build())), "sso_rejected")      // another issuer
    assertEquals(refused(sign(claims("n1").issuer(issuer).build(), otherKey)), "sso_rejected")            // forged signature
    val unsigned = com.nimbusds.jwt.PlainJWT(claims("n1").issuer(issuer).build()).serialize()
    assertEquals(refused(unsigned), "sso_rejected")                                                       // alg none

  test("several mapped roles are refused rather than guessed"):
    val c = claims("n1").claim("groups", java.util.List.of("grp-cash", "grp-ar-mgr")).issuer(issuer).build()
    assertEquals(intercept[Api.HttpError](Sso.identity(settings, c)).code, "sso_many_roles")

  test("full sign-in through the local provider, with PKCE (needs Postgres)"):
    val db = scala.util.Try(i2c.agents.Db.use(_.isValid(2))).getOrElse(false)
    assume(db, "no database")
    val s = settings
    val url = URI.create(Sso.start(s))
    val params = url.getQuery.split('&').map(_.split("=", 2)).map(a => a(0) -> URLDecoder.decode(a(1), UTF_8)).toMap
    assertEquals(params("code_challenge_method"), "S256")
    // the person signs in at the provider, which redirects back with a code
    val subject = "00u-" + java.util.UUID.randomUUID().toString.take(8)
    codes.put("code-1", (params("code_challenge"), claims(params("nonce")).subject(subject).claim("email", s"$subject@acme.example")))
    val first = Sso.callback(s, "code-1", params("state"))
    val user = first match
      case i2c.agents.Users.Ok(token, u) => assert(i2c.agents.Users.session(token).isDefined); u
      case other => fail(s"refused: $other")
    assertEquals(user.role, "cash_analyst")
    // the same state cannot be used twice
    assertEquals(intercept[Api.HttpError](Sso.callback(s, "code-1", params("state"))).code, "sso_state")
    // promoted in the directory: the next sign-in carries the new role
    val p2 = URI.create(Sso.start(s)).getQuery.split('&').map(_.split("=", 2)).map(a => a(0) -> URLDecoder.decode(a(1), UTF_8)).toMap
    codes.put("code-2", (p2("code_challenge"), claims(p2("nonce")).subject(subject).claim("email", s"$subject@acme.example").claim("groups", java.util.List.of("grp-ar-mgr"))))
    Sso.callback(s, "code-2", p2("state")) match
      case i2c.agents.Users.Ok(_, u) => assertEquals((u.id, u.role), (user.id, "ar_manager"))
      case other => fail(s"refused: $other")
    // a wrong PKCE verifier (code stolen in transit) is refused by the provider
    val p3 = URI.create(Sso.start(s)).getQuery.split('&').map(_.split("=", 2)).map(a => a(0) -> URLDecoder.decode(a(1), UTF_8)).toMap
    codes.put("code-3", ("not-the-challenge", claims(p3("nonce")).subject(subject)))
    assertEquals(intercept[Api.HttpError](Sso.callback(s, "code-3", p3("state"))).code, "sso_rejected")
