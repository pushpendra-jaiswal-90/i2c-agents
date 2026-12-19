package i2c.server

import Api.HttpError
import java.math.BigInteger
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets.UTF_8
import java.security.{AlgorithmParameters, KeyFactory, PublicKey, Signature}
import java.security.spec.{ECGenParameterSpec, ECParameterSpec, ECPoint, ECPublicKeySpec, RSAPublicKeySpec}
import java.time.{Duration, Instant}
import java.util.{Base64, Locale}
import scala.util.Try

/** Verifies OIDC ID/access JWTs against a provider's JWKS and maps claims to workspace members via an explicit allowlist. */
object Oidc:
  private val AllowedAlgs = Set("RS256", "ES256")
  private val AllowedRoles = Set("manager", "operator", "approver", "treasury", "viewer")
  private val b64 = Base64.getUrlDecoder

  case class Rule(
    sub: Option[String],
    email: Option[String],
    domain: Option[String],
    group: Option[String],
    role: String,
    companies: Set[String],
    name: Option[String]
  ):
    val specificity: Int =
      if sub.isDefined then 5
      else if email.isDefined then 4
      else if domain.isDefined && group.isDefined then 3
      else if group.isDefined then 2
      else 1

    def matches(tokenSub: String, tokenEmail: Option[String], emailVerified: Boolean, groups: Set[String]): Boolean =
      val subOk = sub.forall(_ == tokenSub)
      val emailOk = email.forall(e => emailVerified && tokenEmail.contains(e))
      val domainOk = domain.forall { d =>
        emailVerified && tokenEmail.exists(e => e.indexOf('@') > 0 && e.substring(e.indexOf('@') + 1) == d)
      }
      val groupOk = group.forall(groups.contains)
      subOk && emailOk && domainOk && groupOk

  case class Config(
    issuer: String,
    audience: String,
    jwksUrl: Option[String],
    groupsClaim: String,
    requireEmailVerified: Boolean,
    allowInsecure: Boolean,
    rules: List[Rule],
    clockSkewSeconds: Long = 60L
  )

  private def isLoopback(host: String): Boolean =
    val h = Option(host).getOrElse("").toLowerCase(Locale.ROOT)
    h == "localhost" || h == "127.0.0.1" || h == "::1" || h == "[::1]"

  def validateUrl(raw: String, allowInsecure: Boolean, label: String): URI =
    val uri = Try(URI.create(raw)).getOrElse(throw IllegalArgumentException(s"Invalid $label URL"))
    val scheme = Option(uri.getScheme).getOrElse("").toLowerCase(Locale.ROOT)
    require(uri.getHost != null && uri.getHost.nonEmpty, s"Invalid $label URL: missing host")
    require(scheme == "https" || (scheme == "http" && (allowInsecure || isLoopback(uri.getHost))),
      s"$label must use https:// (got $raw)")
    uri

  def parseRules(json: String): List[Rule] =
    val arr = Try(ujson.read(json).arr.toList).getOrElse(throw IllegalArgumentException("I2C_OIDC_USERS must be a JSON array"))
    require(arr.nonEmpty, "I2C_OIDC_USERS must contain at least one rule")
    arr.map { u =>
      def optStr(k: String): Option[String] = u.obj.get(k).flatMap(v => if v.isNull then None else Some(v.str.trim)).filter(_.nonEmpty)
      val sub = optStr("sub")
      val email = optStr("email").map(_.toLowerCase(Locale.ROOT))
      val domain = optStr("domain").map(_.toLowerCase(Locale.ROOT).stripPrefix("@"))
      val group = optStr("group")
      require(sub.isDefined || email.isDefined || domain.isDefined || group.isDefined,
        "Each I2C_OIDC_USERS rule must specify at least one of sub, email, domain, or group")
      require(domain.forall(d => !d.contains('@') && !d.contains('/') && d.contains('.')),
        s"Invalid domain in I2C_OIDC_USERS: ${domain.getOrElse("")}")
      val role = u("role").str.trim
      val companies = u("companies").arr.map(_.str.trim).toSet
      require(AllowedRoles(role) && companies.nonEmpty && companies.forall(c => c == "*" || i2c.api.Validate.tenantId(c)),
        s"Invalid role or companies in I2C_OIDC_USERS for role '$role'")
      val name = optStr("name")
      require(name.forall(n => n.length >= 2 && n.length <= 80), "Invalid name in I2C_OIDC_USERS")
      Rule(sub, email, domain, group, role, companies, name)
    }

  def configure(env: Map[String, String]): Option[Verifier] =
    env.get("I2C_OIDC_ISSUER").map(_.trim).filter(_.nonEmpty).map { issuer =>
      val allowInsecure = env.get("I2C_OIDC_ALLOW_INSECURE").contains("true")
      validateUrl(issuer, allowInsecure, "I2C_OIDC_ISSUER")
      val audience = env.get("I2C_OIDC_AUDIENCE").orElse(env.get("I2C_OIDC_CLIENT_ID")).map(_.trim).filter(_.nonEmpty)
        .getOrElse(throw IllegalArgumentException("I2C_OIDC_AUDIENCE (or I2C_OIDC_CLIENT_ID) is required when I2C_OIDC_ISSUER is set"))
      val jwksUrl = env.get("I2C_OIDC_JWKS_URL").map(_.trim).filter(_.nonEmpty)
      jwksUrl.foreach(u => validateUrl(u, allowInsecure, "I2C_OIDC_JWKS_URL"))
      val groupsClaim = env.get("I2C_OIDC_GROUPS_CLAIM").map(_.trim).filter(_.nonEmpty).getOrElse("groups")
      val requireEmailVerified = !env.get("I2C_OIDC_REQUIRE_EMAIL_VERIFIED").exists(_.equalsIgnoreCase("false"))
      val rulesJson = env.get("I2C_OIDC_USERS").map(_.trim).filter(_.nonEmpty)
        .getOrElse(throw IllegalArgumentException("I2C_OIDC_USERS allowlist is required when I2C_OIDC_ISSUER is set"))
      val cfg = Config(issuer, audience, jwksUrl, groupsClaim, requireEmailVerified, allowInsecure, parseRules(rulesJson))
      new Verifier(cfg, new HttpJwksSource(cfg))
    }

  trait JwksSource:
    def fetch(): ujson.Value

  final class HttpJwksSource(cfg: Config) extends JwksSource:
    private lazy val client = HttpClient.newBuilder()
      .connectTimeout(Duration.ofSeconds(5))
      .followRedirects(HttpClient.Redirect.NEVER)
      .build()

    private def getJson(uri: URI): ujson.Value =
      val req = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).GET().build()
      val res = client.send(req, HttpResponse.BodyHandlers.ofString(UTF_8))
      if res.statusCode() != 200 then throw HttpError(503, "oidc_unavailable", s"Identity provider returned HTTP ${res.statusCode()}")
      ujson.read(res.body())

    private def resolveJwksUri(): URI = cfg.jwksUrl match
      case Some(u) => validateUrl(u, cfg.allowInsecure, "I2C_OIDC_JWKS_URL")
      case None =>
        val discoveryUrl = cfg.issuer.stripSuffix("/") + "/.well-known/openid-configuration"
        val doc = getJson(validateUrl(discoveryUrl, cfg.allowInsecure, "OIDC discovery URL"))
        val discoveredIssuer = doc.obj.get("issuer").map(_.str).getOrElse("")
        if discoveredIssuer != cfg.issuer then
          throw HttpError(503, "oidc_unavailable", "Identity provider issuer mismatch")
        val jwksUri = doc.obj.get("jwks_uri").map(_.str).getOrElse(
          throw HttpError(503, "oidc_unavailable", "Identity provider discovery missing jwks_uri"))
        validateUrl(jwksUri, cfg.allowInsecure, "jwks_uri")

    def fetch(): ujson.Value = getJson(resolveJwksUri())

  private case class JwkEntry(kid: Option[String], alg: Option[String], kty: String, key: PublicKey)

  private lazy val p256Params: ECParameterSpec =
    val ap = AlgorithmParameters.getInstance("EC")
    ap.init(new ECGenParameterSpec("secp256r1"))
    ap.getParameterSpec(classOf[ECParameterSpec])

  private def parseJwk(jwk: ujson.Value): Option[JwkEntry] = Try {
    val obj = jwk.obj
    val use = obj.get("use").map(_.str)
    if use.exists(_ != "sig") then None
    else
      val kty = obj("kty").str
      val kid = obj.get("kid").map(_.str).filter(_.nonEmpty)
      val alg = obj.get("alg").map(_.str).filter(_.nonEmpty)
      val keyOpt: Option[PublicKey] = kty match
        case "RSA" =>
          val n = new BigInteger(1, b64.decode(obj("n").str))
          val e = new BigInteger(1, b64.decode(obj("e").str))
          Some(KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(n, e)))
        case "EC" if obj.get("crv").map(_.str).contains("P-256") =>
          val x = new BigInteger(1, b64.decode(obj("x").str))
          val y = new BigInteger(1, b64.decode(obj("y").str))
          Some(KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(new ECPoint(x, y), p256Params)))
        case _ => None
      keyOpt.map(k => JwkEntry(kid, alg, kty, k))
  }.toOption.flatten

  /** Converts a JWS raw R||S ECDSA signature (64 bytes for P-256) into ASN.1 DER format for Java's Signature API. */
  private[server] def rawEcdsaToDer(raw: Array[Byte], partSize: Int = 32): Array[Byte] =
    if raw.length != partSize * 2 then throw IllegalArgumentException("Invalid ECDSA signature length")
    def encodeInt(bytes: Array[Byte]): Array[Byte] =
      var start = 0
      while start < bytes.length - 1 && bytes(start) == 0 do start += 1
      val trimmed = bytes.slice(start, bytes.length)
      val padded = if (trimmed(0) & 0x80) != 0 then Array[Byte](0) ++ trimmed else trimmed
      Array[Byte](0x02, padded.length.toByte) ++ padded
    val r = encodeInt(raw.slice(0, partSize))
    val s = encodeInt(raw.slice(partSize, partSize * 2))
    val bodyLen = r.length + s.length
    val lenBytes = if bodyLen < 128 then Array[Byte](bodyLen.toByte) else Array[Byte](0x81.toByte, bodyLen.toByte)
    Array[Byte](0x30) ++ lenBytes ++ r ++ s

  private def verifySignature(alg: String, key: PublicKey, signingInput: Array[Byte], sigBytes: Array[Byte]): Boolean =
    Try {
      alg match
        case "RS256" =>
          val sig = Signature.getInstance("SHA256withRSA")
          sig.initVerify(key)
          sig.update(signingInput)
          sig.verify(sigBytes)
        case "ES256" =>
          val der = rawEcdsaToDer(sigBytes, 32)
          val sig = Signature.getInstance("SHA256withECDSA")
          sig.initVerify(key)
          sig.update(signingInput)
          sig.verify(der)
        case _ => false
    }.getOrElse(false)

  final class Verifier(val cfg: Config, source: JwksSource, clock: () => Instant = () => Instant.now()):
    private val cacheTtl = Duration.ofHours(1)
    private val minRefreshInterval = Duration.ofSeconds(60)
    @volatile private var cachedKeys: List[JwkEntry] = Nil
    @volatile private var lastFetch: Instant = Instant.EPOCH

    private def loadKeys(force: Boolean): List[JwkEntry] = synchronized {
      val now = clock()
      val stale = Duration.between(lastFetch, now).compareTo(cacheTtl) >= 0
      val canRefresh = Duration.between(lastFetch, now).compareTo(minRefreshInterval) >= 0
      if cachedKeys.isEmpty || stale || (force && canRefresh) then
        Try(source.fetch()).toOption match
          case None =>
            if cachedKeys.isEmpty then throw HttpError(503, "oidc_unavailable", "Cannot fetch identity provider signing keys")
          case Some(doc) =>
            val parsed = Try(doc("keys").arr.toList.flatMap(parseJwk)).getOrElse(Nil)
            if parsed.nonEmpty then
              cachedKeys = parsed
              lastFetch = now
            else if cachedKeys.isEmpty then
              throw HttpError(503, "oidc_unavailable", "Identity provider returned no supported signing keys")
      cachedKeys
    }

    private def findKey(kid: Option[String], alg: String): Option[JwkEntry] =
      val expectedKty = if alg.startsWith("RS") then "RSA" else "EC"
      def candidates(keys: List[JwkEntry]) =
        val compatible = keys.filter(k => k.kty == expectedKty && k.alg.forall(_ == alg))
        kid match
          case Some(id) => compatible.filter(_.kid.contains(id))
          case None => if compatible.size == 1 then compatible else Nil
      val first = candidates(loadKeys(force = false))
      if first.nonEmpty then first.headOption
      else candidates(loadKeys(force = true)).headOption

    private def unauthorized(msg: String = "Sign in again to continue"): Nothing =
      throw HttpError(401, "unauthorized", msg)

    private def sanitizeName(raw: String): String =
      val trimmed = raw.replaceAll("\\s+", " ").trim
      if trimmed.length >= 2 then trimmed.take(80) else "OIDC User"

    def verifyAndMap(token: String): Access.Member =
      val parts = token.split("\\.", -1)
      if parts.length != 3 || parts.exists(_.isEmpty) then unauthorized()
      val headerJson = Try(ujson.read(new String(b64.decode(parts(0)), UTF_8))).getOrElse(unauthorized())
      val alg = headerJson.obj.get("alg").map(_.str).getOrElse("")
      if !AllowedAlgs(alg) then unauthorized("Unsupported token algorithm")
      val kid = headerJson.obj.get("kid").map(_.str).filter(_.nonEmpty)
      val entry = findKey(kid, alg).getOrElse(unauthorized("Unknown signing key"))
      val sigBytes = Try(b64.decode(parts(2))).getOrElse(unauthorized())
      val signingInput = s"${parts(0)}.${parts(1)}".getBytes(UTF_8)
      if !verifySignature(alg, entry.key, signingInput, sigBytes) then unauthorized("Invalid token signature")

      val claims = Try(ujson.read(new String(b64.decode(parts(1)), UTF_8)).obj).getOrElse(unauthorized())
      val now = clock().getEpochSecond
      val skew = cfg.clockSkewSeconds

      val iss = claims.get("iss").flatMap(v => Try(v.str).toOption).getOrElse("")
      if iss != cfg.issuer then unauthorized("Token issuer mismatch")

      val audOk = claims.get("aud") match
        case Some(ujson.Str(s)) => s == cfg.audience
        case Some(ujson.Arr(xs)) =>
          val list = xs.toList.flatMap(v => Try(v.str).toOption)
          val hasAud = list.contains(cfg.audience)
          val azpOk = list.size <= 1 || claims.get("azp").flatMap(v => Try(v.str).toOption).forall(_ == cfg.audience)
          hasAud && azpOk
        case _ => false
      if !audOk then unauthorized("Token audience mismatch")

      val exp = claims.get("exp").flatMap(v => Try(v.num.toLong).toOption).getOrElse(unauthorized("Token missing expiry"))
      if now - skew >= exp then unauthorized("Token expired")

      claims.get("nbf").flatMap(v => Try(v.num.toLong).toOption).foreach { nbf =>
        if now + skew < nbf then unauthorized("Token not yet valid")
      }
      claims.get("iat").flatMap(v => Try(v.num.toLong).toOption).foreach { iat =>
        if iat > now + skew + 300 then unauthorized("Token issued in the future")
      }

      val sub = claims.get("sub").flatMap(v => Try(v.str.trim).toOption).filter(_.nonEmpty).getOrElse(unauthorized("Token missing subject"))
      val email = claims.get("email").flatMap(v => if v.isNull then None else Try(v.str.trim.toLowerCase(Locale.ROOT)).toOption).filter(_.nonEmpty)
      val emailVerified =
        if !cfg.requireEmailVerified then email.isDefined
        else claims.get("email_verified") match
          case Some(ujson.Bool(b)) => b
          case Some(ujson.Str(s)) => s.equalsIgnoreCase("true")
          case _ => false
      val groups: Set[String] = claims.get(cfg.groupsClaim) match
        case Some(ujson.Arr(xs)) => xs.toList.flatMap(v => Try(v.str.trim).toOption).filter(_.nonEmpty).toSet
        case Some(ujson.Str(s)) if s.trim.nonEmpty => Set(s.trim)
        case _ => Set.empty

      val matched = cfg.rules.zipWithIndex
        .filter { case (rule, _) => rule.matches(sub, email, emailVerified, groups) }
        .sortBy { case (rule, idx) => (-rule.specificity, idx) }
        .headOption.map(_._1)
        .getOrElse(throw HttpError(403, "not_authorized", "Your account is not authorized for this workspace"))

      val claimName = claims.get("name").flatMap(v => Try(v.str).toOption)
        .orElse(claims.get("preferred_username").flatMap(v => Try(v.str).toOption))
        .orElse(email)
        .getOrElse(sub)
      val displayName = matched.name.getOrElse(sanitizeName(claimName))
      Access.Member(displayName, matched.role, matched.companies, subject = Some(s"${cfg.issuer}|$sub"), email = email, authMethod = "oidc")
