package i2c.server

import java.math.BigInteger
import java.nio.charset.StandardCharsets.UTF_8
import java.security.{KeyPair, KeyPairGenerator, Signature}
import java.security.interfaces.{ECPublicKey, RSAPublicKey}
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.util.Base64

class OidcSpec extends munit.FunSuite:
  private val b64 = Base64.getUrlEncoder.withoutPadding()
  private val issuer = "https://idp.example.com"
  private val audience = "i2c-web-client"
  private val now = Instant.parse("2026-12-19T12:00:00Z")

  private lazy val rsaPair: KeyPair =
    val kpg = KeyPairGenerator.getInstance("RSA")
    kpg.initialize(2048)
    kpg.generateKeyPair()

  private lazy val ecPair: KeyPair =
    val kpg = KeyPairGenerator.getInstance("EC")
    kpg.initialize(new ECGenParameterSpec("secp256r1"))
    kpg.generateKeyPair()

  private def toFixed(value: BigInteger, size: Int): Array[Byte] =
    val raw = value.toByteArray
    if raw.length == size then raw
    else if raw.length > size then raw.takeRight(size)
    else Array.fill[Byte](size - raw.length)(0) ++ raw

  private def rsaJwk(kid: String, pair: KeyPair = rsaPair): ujson.Obj =
    val pub = pair.getPublic.asInstanceOf[RSAPublicKey]
    ujson.Obj("kty" -> "RSA", "use" -> "sig", "alg" -> "RS256", "kid" -> kid,
      "n" -> b64.encodeToString(pub.getModulus.toByteArray.dropWhile(_ == 0)),
      "e" -> b64.encodeToString(pub.getPublicExponent.toByteArray.dropWhile(_ == 0)))

  private def ecJwk(kid: String, pair: KeyPair = ecPair): ujson.Obj =
    val pub = pair.getPublic.asInstanceOf[ECPublicKey]
    ujson.Obj("kty" -> "EC", "crv" -> "P-256", "use" -> "sig", "alg" -> "ES256", "kid" -> kid,
      "x" -> b64.encodeToString(toFixed(pub.getW.getAffineX, 32)),
      "y" -> b64.encodeToString(toFixed(pub.getW.getAffineY, 32)))

  private def derToRawEcdsa(der: Array[Byte], size: Int = 32): Array[Byte] =
    var idx = 2
    if (der(1) & 0x80) != 0 then idx += 1
    assert(der(idx) == 0x02); val rLen = der(idx + 1) & 0xff
    val r = der.slice(idx + 2, idx + 2 + rLen)
    idx = idx + 2 + rLen
    assert(der(idx) == 0x02); val sLen = der(idx + 1) & 0xff
    val s = der.slice(idx + 2, idx + 2 + sLen)
    toFixed(new BigInteger(1, r), size) ++ toFixed(new BigInteger(1, s), size)

  private def signJwt(header: ujson.Obj, payload: ujson.Obj, alg: String, pair: KeyPair): String =
    val input = b64.encodeToString(header.render().getBytes(UTF_8)) + "." + b64.encodeToString(payload.render().getBytes(UTF_8))
    val sigBytes = alg match
      case "RS256" =>
        val s = Signature.getInstance("SHA256withRSA")
        s.initSign(pair.getPrivate)
        s.update(input.getBytes(UTF_8))
        s.sign()
      case "ES256" =>
        val s = Signature.getInstance("SHA256withECDSA")
        s.initSign(pair.getPrivate)
        s.update(input.getBytes(UTF_8))
        derToRawEcdsa(s.sign())
      case "none" => Array.emptyByteArray
    input + "." + b64.encodeToString(sigBytes)

  private def baseClaims: ujson.Obj = ujson.Obj(
    "iss" -> issuer,
    "aud" -> audience,
    "sub" -> "user-123",
    "email" -> "anita@firm.com",
    "email_verified" -> true,
    "name" -> "Anita Rao",
    "exp" -> (now.getEpochSecond + 3600).toDouble,
    "iat" -> now.getEpochSecond.toDouble
  )

  private val rulesJson =
    """[
      |  {"domain":"firm.com","role":"viewer","companies":["north"]},
      |  {"group":"i2c-approvers","role":"approver","companies":["north"]},
      |  {"domain":"firm.com","group":"i2c-treasury","role":"treasury","companies":["north","south"]},
      |  {"email":"anita@firm.com","role":"manager","companies":["*"],"name":"Anita Admin"},
      |  {"sub":"special-sub","role":"operator","companies":["north"]}
      |]""".stripMargin

  private def makeVerifier(jwks: => ujson.Value, requireEmailVerified: Boolean = true, at: () => Instant = () => now): Oidc.Verifier =
    val cfg = Oidc.Config(issuer, audience, None, "groups", requireEmailVerified, allowInsecure = false, Oidc.parseRules(rulesJson))
    new Oidc.Verifier(cfg, () => jwks, at)

  test("verifies RS256 and ES256 tokens and applies most specific rule"):
    val v = makeVerifier(ujson.Obj("keys" -> ujson.Arr(rsaJwk("r1"), ecJwk("e1"))))
    val rsToken = signJwt(ujson.Obj("alg" -> "RS256", "kid" -> "r1"), baseClaims, "RS256", rsaPair)
    val anita = v.verifyAndMap(rsToken)
    assertEquals(anita.name, "Anita Admin")
    assertEquals(anita.role, "manager")
    assertEquals(anita.companies, Set("*"))
    assertEquals(anita.authMethod, "oidc")
    assertEquals(anita.email, Some("anita@firm.com"))

    // ES256 token matching domain + group (beats group alone and domain alone)
    val ecClaims = baseClaims.copy()
    ecClaims("sub") = "user-456"
    ecClaims("email") = "ravi@firm.com"
    ecClaims("groups") = ujson.Arr("i2c-approvers", "i2c-treasury")
    val esToken = signJwt(ujson.Obj("alg" -> "ES256", "kid" -> "e1"), ecClaims, "ES256", ecPair)
    val ravi = v.verifyAndMap(esToken)
    assertEquals(ravi.role, "treasury")
    assertEquals(ravi.companies, Set("north", "south"))

    // sub rule beats email rule
    val subClaims = baseClaims.copy()
    subClaims("sub") = "special-sub"
    val special = v.verifyAndMap(signJwt(ujson.Obj("alg" -> "RS256", "kid" -> "r1"), subClaims, "RS256", rsaPair))
    assertEquals(special.role, "operator")

  test("rejects bad signatures, alg none, wrong issuer, wrong audience, expiry, and future nbf"):
    val v = makeVerifier(ujson.Obj("keys" -> ujson.Arr(rsaJwk("r1"))))
    val otherPair = { val kpg = KeyPairGenerator.getInstance("RSA"); kpg.initialize(2048); kpg.generateKeyPair() }

    assertEquals(intercept[Api.HttpError](v.verifyAndMap(
      signJwt(ujson.Obj("alg" -> "RS256", "kid" -> "r1"), baseClaims, "RS256", otherPair))).status, 401)
    assertEquals(intercept[Api.HttpError](v.verifyAndMap(
      signJwt(ujson.Obj("alg" -> "none", "kid" -> "r1"), baseClaims, "none", rsaPair))).status, 401)

    val badIss = baseClaims.copy(); badIss("iss") = "https://evil.example.com"
    assertEquals(intercept[Api.HttpError](v.verifyAndMap(
      signJwt(ujson.Obj("alg" -> "RS256", "kid" -> "r1"), badIss, "RS256", rsaPair))).status, 401)

    val badAud = baseClaims.copy(); badAud("aud") = "other-app"
    assertEquals(intercept[Api.HttpError](v.verifyAndMap(
      signJwt(ujson.Obj("alg" -> "RS256", "kid" -> "r1"), badAud, "RS256", rsaPair))).status, 401)

    val badAzp = baseClaims.copy(); badAzp("aud") = ujson.Arr(audience, "other"); badAzp("azp") = "other"
    assertEquals(intercept[Api.HttpError](v.verifyAndMap(
      signJwt(ujson.Obj("alg" -> "RS256", "kid" -> "r1"), badAzp, "RS256", rsaPair))).status, 401)

    val expired = baseClaims.copy(); expired("exp") = (now.getEpochSecond - 120).toDouble
    assertEquals(intercept[Api.HttpError](v.verifyAndMap(
      signJwt(ujson.Obj("alg" -> "RS256", "kid" -> "r1"), expired, "RS256", rsaPair))).status, 401)

    val futureNbf = baseClaims.copy(); futureNbf("nbf") = (now.getEpochSecond + 300).toDouble
    assertEquals(intercept[Api.HttpError](v.verifyAndMap(
      signJwt(ujson.Obj("alg" -> "RS256", "kid" -> "r1"), futureNbf, "RS256", rsaPair))).status, 401)

  test("default deny, exact domain matching, and email_verified enforcement"):
    val v = makeVerifier(ujson.Obj("keys" -> ujson.Arr(rsaJwk("r1"))))

    val spoofDomain = baseClaims.copy(); spoofDomain("sub") = "x"; spoofDomain("email") = "user@evil-firm.com"
    assertEquals(intercept[Api.HttpError](v.verifyAndMap(
      signJwt(ujson.Obj("alg" -> "RS256", "kid" -> "r1"), spoofDomain, "RS256", rsaPair))).status, 403)

    val unverified = baseClaims.copy(); unverified("email_verified") = false
    assertEquals(intercept[Api.HttpError](v.verifyAndMap(
      signJwt(ujson.Obj("alg" -> "RS256", "kid" -> "r1"), unverified, "RS256", rsaPair))).status, 403)

    // When requireEmailVerified is false, Entra-style tokens without email_verified match
    val vNoVerify = makeVerifier(ujson.Obj("keys" -> ujson.Arr(rsaJwk("r1"))), requireEmailVerified = false)
    val noClaim = baseClaims.copy(); noClaim.obj.remove("email_verified")
    assertEquals(vNoVerify.verifyAndMap(
      signJwt(ujson.Obj("alg" -> "RS256", "kid" -> "r1"), noClaim, "RS256", rsaPair)).role, "manager")

  test("JWKS rotates on unknown kid after refresh interval"):
    var currentTime = now
    var active = ujson.Obj("keys" -> ujson.Arr(rsaJwk("old")))
    val v = makeVerifier(active, at = () => currentTime)
    // Prime cache with "old"
    val oldTok = signJwt(ujson.Obj("alg" -> "RS256", "kid" -> "old"), baseClaims, "RS256", rsaPair)
    assertEquals(v.verifyAndMap(oldTok).role, "manager")
    // Rotate to "new" and advance clock past 60s refresh floor
    active = ujson.Obj("keys" -> ujson.Arr(ecJwk("new")))
    currentTime = now.plusSeconds(120)
    val newTok = signJwt(ujson.Obj("alg" -> "ES256", "kid" -> "new"), baseClaims, "ES256", ecPair)
    assertEquals(v.verifyAndMap(newTok).role, "manager")

  test("OIDC works alone or alongside workspace keys, and voiceKey stays stable"):
    val v = makeVerifier(ujson.Obj("keys" -> ujson.Arr(rsaJwk("r1"))))
    val jwt = signJwt(ujson.Obj("alg" -> "RS256", "kid" -> "r1"), baseClaims, "RS256", rsaPair)
    val oidcOnly = Access.configure(Map.empty, Some(v))
    val m = oidcOnly.authenticate(Some("Bearer " + jwt))
    assertEquals(m.role, "manager")
    assertEquals(m.voiceKey("Bearer token1"), m.voiceKey("Bearer token2"))

    val key = "K" * 40
    val combined = Access.configure(Map("I2C_KEY" -> key), Some(v))
    val owner = combined.authenticate(Some("Bearer " + key))
    assertEquals(owner.role, "individual")
    assertEquals(owner.voiceKey("Bearer " + key), "Bearer " + key)
    assertEquals(combined.authenticate(Some("Bearer " + jwt)).role, "manager")

  test("configuration rejects insecure issuer and invalid rules"):
    intercept[IllegalArgumentException](Oidc.configure(Map(
      "I2C_OIDC_ISSUER" -> "http://evil.example.com",
      "I2C_OIDC_AUDIENCE" -> "app",
      "I2C_OIDC_USERS" -> """[{"domain":"firm.com","role":"viewer","companies":["north"]}]"""
    )))
    // Loopback http allowed for local IdP testing
    assert(Oidc.configure(Map(
      "I2C_OIDC_ISSUER" -> "http://localhost:8080/realms/i2c",
      "I2C_OIDC_AUDIENCE" -> "app",
      "I2C_OIDC_USERS" -> """[{"domain":"firm.com","role":"viewer","companies":["north"]}]"""
    )).isDefined)
    intercept[IllegalArgumentException](Oidc.parseRules("""[{"role":"viewer","companies":["north"]}]"""))
    intercept[IllegalArgumentException](Oidc.parseRules("""[{"domain":"firm.com","role":"individual","companies":["*"]}]"""))
