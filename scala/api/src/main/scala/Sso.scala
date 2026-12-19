package i2c.server

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.jwk.source.{JWKSource, JWKSourceBuilder}
import com.nimbusds.jose.proc.{JWSVerificationKeySelector, SecurityContext}
import com.nimbusds.jwt.{JWTClaimsSet, SignedJWT}
import com.nimbusds.jwt.proc.{DefaultJWTClaimsVerifier, DefaultJWTProcessor}
import i2c.agents.{Secrets, Users}
import Api.HttpError
import java.net.{URI, URLEncoder}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.time.Duration
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import scala.jdk.CollectionConverters.*

/** Single sign-on with any OpenID Connect provider (Microsoft Entra ID, Okta, Google Workspace, Keycloak ...):
  * authorization code flow with PKCE (S256), state and nonce, and the ID token checked against the provider's published
  * keys (RS256 or ES256), issuer, audience, expiry and nonce. The person's role and companies come from claims the
  * provider sends (OIDC_ROLE_CLAIM, default "groups", mapped through OIDC_ROLE_MAP; OIDC_TENANT_CLAIM, default
  * "i2c_tenants", else OIDC_DEFAULT_TENANTS), so access is managed where the company manages people.
  *
  *   OIDC_ISSUER          https://login.microsoftonline.com/<tenant>/v2.0
  *   OIDC_CLIENT_ID       the app registration's client id
  *   OIDC_CLIENT_SECRET   or the secret "oidc.client-secret" in the secrets store
  *   OIDC_REDIRECT_URI    https://<console>/api/sso/callback
  *   OIDC_ROLE_MAP        {"i2c-cash-analysts":"cash_analyst","i2c-ar-managers":"ar_manager"}
  */
object Sso:
  final case class Settings(issuer: String, clientId: String, clientSecret: Option[String], redirectUri: String, roleClaim: String,
                            roleMap: Map[String, String], tenantClaim: String, defaultTenants: Set[String], scopes: String)
  final case class Endpoints(authorize: String, token: String, jwks: String)
  final case class Pending(nonce: String, verifier: String, expires: Long)
  final case class Identity(issuer: String, subject: String, email: Option[String], name: String, role: String, tenants: Set[String])

  def settings(env: Map[String, String] = sys.env): Option[Settings] =
    for
      issuer <- env.get("OIDC_ISSUER").filter(_.nonEmpty)
      client <- env.get("OIDC_CLIENT_ID").filter(_.nonEmpty)
      redirect <- env.get("OIDC_REDIRECT_URI").filter(_.nonEmpty)
    yield Settings(issuer.stripSuffix("/"), client, env.get("OIDC_CLIENT_SECRET").filter(_.nonEmpty), redirect,
      env.getOrElse("OIDC_ROLE_CLAIM", "groups"),
      env.get("OIDC_ROLE_MAP").filter(_.nonEmpty).map(j => ujson.read(j).obj.map((k, v) => k -> v.str).toMap).getOrElse(Map.empty),
      env.getOrElse("OIDC_TENANT_CLAIM", "i2c_tenants"),
      env.get("OIDC_DEFAULT_TENANTS").map(_.split(',').map(_.trim).filter(_.nonEmpty).toSet).getOrElse(Set.empty),
      env.getOrElse("OIDC_SCOPES", "openid email profile"))

  lazy val configured: Option[Settings] = settings()
  private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build()
  private val pending = ConcurrentHashMap[String, Pending]()
  private val discovered = ConcurrentHashMap[String, (Endpoints, JWKSource[SecurityContext])]()
  private val rnd = java.security.SecureRandom()

  private def random(n: Int = 32) = { val b = new Array[Byte](n); rnd.nextBytes(b); Base64.getUrlEncoder.withoutPadding.encodeToString(b) }
  private def enc(s: String) = URLEncoder.encode(s, UTF_8)
  def challenge(verifier: String): String =
    Base64.getUrlEncoder.withoutPadding.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(UTF_8)))

  def discover(s: Settings): (Endpoints, JWKSource[SecurityContext]) = discovered.computeIfAbsent(s.issuer, _ => {
    val res = http.send(HttpRequest.newBuilder(URI.create(s.issuer + "/.well-known/openid-configuration")).timeout(Duration.ofSeconds(10)).GET().build(),
      HttpResponse.BodyHandlers.ofString())
    if res.statusCode() != 200 then throw HttpError(502, "sso_unavailable", s"the identity provider's discovery document answered ${res.statusCode()}")
    val d = ujson.read(res.body())
    if d("issuer").str.stripSuffix("/") != s.issuer then throw HttpError(502, "sso_misconfigured", "the discovery document names another issuer")
    val ep = Endpoints(d("authorization_endpoint").str, d("token_endpoint").str, d("jwks_uri").str)
    (ep, JWKSourceBuilder.create[SecurityContext](URI.create(ep.jwks).toURL).retrying(true).build())
  })

  /** Where to send the browser. */
  def start(s: Settings): String =
    val now = System.currentTimeMillis()
    pending.entrySet().removeIf(_.getValue.expires < now)
    if pending.size > 10000 then throw HttpError(429, "too_many_sign_ins", "too many sign-ins in progress; try again shortly")
    val (ep, _) = discover(s)
    val state = random(); val nonce = random(); val verifier = random(48)
    pending.put(state, Pending(nonce, verifier, now + 10 * 60 * 1000))
    s"${ep.authorize}?response_type=code&client_id=${enc(s.clientId)}&redirect_uri=${enc(s.redirectUri)}&scope=${enc(s.scopes)}" +
      s"&state=${enc(state)}&nonce=${enc(nonce)}&code_challenge=${enc(challenge(verifier))}&code_challenge_method=S256"

  /** Check an ID token: signature against the provider's keys, issuer, audience, expiry (60 s skew) and nonce. */
  def verify(s: Settings, jwks: JWKSource[SecurityContext], idToken: String, nonce: String): JWTClaimsSet =
    val p = DefaultJWTProcessor[SecurityContext]()
    p.setJWSKeySelector(JWSVerificationKeySelector[SecurityContext](Set(JWSAlgorithm.RS256, JWSAlgorithm.ES256, JWSAlgorithm.PS256).asJava, jwks))
    val v = DefaultJWTClaimsVerifier[SecurityContext](s.clientId,
      JWTClaimsSet.Builder().issuer(s.issuer).claim("nonce", nonce).build(), Set("sub", "exp", "iat").asJava)
    v.setMaxClockSkew(60)
    p.setJWTClaimsSetVerifier(v)
    try p.process(SignedJWT.parse(idToken), null)
    catch case e: Exception => throw HttpError(401, "sso_rejected", s"the identity provider's token did not verify: ${e.getMessage}")

  /** Role and companies from the claims. The most privileged mapped role does not win: several mapped roles are
    * refused, so a person in two groups is fixed in the directory rather than guessed at here. */
  def identity(s: Settings, c: JWTClaimsSet): Identity =
    def strings(name: String): List[String] = Option(c.getClaim(name)) match
      case Some(l: java.util.List[?]) => l.asScala.map(String.valueOf).toList
      case Some(v) => String.valueOf(v).split("[ ,]").filter(_.nonEmpty).toList
      case None => Nil
    val roles = strings(s.roleClaim).flatMap(s.roleMap.get).distinct
    val role = roles match
      case List(r) => r
      case Nil => throw HttpError(403, "sso_no_role", s"your account has no i2c role (claim ${s.roleClaim}); ask your administrator")
      case many => throw HttpError(403, "sso_many_roles", s"your account maps to several i2c roles (${many.mkString(", ")}); ask your administrator to keep one")
    val tenants = strings(s.tenantClaim).toSet match
      case t if t.nonEmpty => t
      case _ => s.defaultTenants
    val email = Option(c.getStringClaim("email")).filter(_.contains("@"))
    val name = Option(c.getStringClaim("name")).orElse(email).getOrElse(c.getSubject)
    Identity(c.getIssuer, c.getSubject, email, name, role, tenants)

  /** The provider sent the browser back with a code: exchange it, verify, sign the person in. */
  def callback(s: Settings, code: String, state: String): Users.Login =
    val p = Option(pending.remove(state)).filter(_.expires > System.currentTimeMillis())
      .getOrElse(throw HttpError(400, "sso_state", "this sign-in link expired or was already used; start again"))
    val (ep, jwks) = discover(s)
    val secret = s.clientSecret.orElse(Secrets.resolve("*", "oidc.client-secret", "OIDC_CLIENT_SECRET", "sso"))
    val form = Map("grant_type" -> "authorization_code", "code" -> code, "redirect_uri" -> s.redirectUri, "code_verifier" -> p.verifier,
      "client_id" -> s.clientId).map((k, v) => s"$k=${enc(v)}").mkString("&")
    val req = HttpRequest.newBuilder(URI.create(ep.token)).timeout(Duration.ofSeconds(10)).header("Content-Type", "application/x-www-form-urlencoded")
    secret.foreach(sec => req.header("Authorization", "Basic " + Base64.getEncoder.encodeToString(s"${enc(s.clientId)}:${enc(sec)}".getBytes(UTF_8))))
    val res = http.send(req.POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofString())
    if res.statusCode() != 200 then throw HttpError(401, "sso_rejected", s"the identity provider refused the code (${res.statusCode()})")
    val idToken = ujson.read(res.body()).obj.get("id_token").map(_.str).getOrElse(throw HttpError(401, "sso_rejected", "no ID token in the answer"))
    val who = identity(s, verify(s, jwks, idToken, p.nonce))
    if who.tenants.isEmpty then throw HttpError(403, "sso_no_company", "your account has no i2c company; ask your administrator")
    Users.externalLogin(who.issuer, who.subject, who.email, who.name, who.role, who.tenants)
