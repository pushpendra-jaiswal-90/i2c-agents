package i2c.agents

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.{GCMParameterSpec, SecretKeySpec}

/** Encrypted secrets store for connector credentials (bank API keys, SFTP passwords, WhatsApp and email tokens,
  * bureau keys, webhook signing secrets). Values are sealed with AES-256-GCM under a master key that never enters the
  * database; the tenant and the secret's name are bound in as associated data, so a ciphertext copied to another row
  * does not open. Values are never listed or logged: people see names, versions and dates only, and every read and
  * change is audited.
  *
  * Master keys come from I2C_MASTER_KEYS ("v2:<base64>,v1:<base64>", newest first) or the file named by
  * I2C_MASTER_KEY_FILE. `rotate` re-seals every secret under the newest key. In a cloud deployment the master key lives
  * in the managed key store (Azure Key Vault) and reaches the service as that environment variable. In local demo
  * mode only, a key is generated into DATA_DIR/credentials/master.key. */
object Secrets:
  final case class Info(tenant: String, name: String, keyVersion: String, createdBy: String, createdAt: String, rotatedAt: Option[String], lastReadAt: Option[String]):
    def json = ujson.Obj("tenant" -> tenant, "name" -> name, "keyVersion" -> keyVersion, "createdBy" -> createdBy, "createdAt" -> createdAt,
      "rotatedAt" -> rotatedAt.map(ujson.Str(_)).getOrElse(ujson.Null), "lastReadAt" -> lastReadAt.map(ujson.Str(_)).getOrElse(ujson.Null))

  private val rnd = SecureRandom()
  private val NamePattern = "[a-z0-9][a-z0-9._-]{1,79}".r

  private def parseKeys(spec: String): List[(String, Array[Byte])] =
    spec.split(',').toList.map(_.trim).filter(_.nonEmpty).map { kv =>
      val (v, b64) = kv.split(":", 2) match
        case Array(v, k) => (v, k)
        case _ => throw ToolError("bad_master_key", "I2C_MASTER_KEYS entries are version:base64")
      val key = Base64.getDecoder.decode(b64)
      if key.length != 32 then throw ToolError("bad_master_key", s"master key $v must be 32 bytes")
      v -> key
    }

  /** Newest first. */
  lazy val keys: List[(String, Array[Byte])] =
    sys.env.get("I2C_MASTER_KEYS").filter(_.nonEmpty).map(parseKeys)
      .orElse(sys.env.get("I2C_MASTER_KEY_FILE").filter(_.nonEmpty).map(f => parseKeys(Files.readString(Paths.get(f)).trim)))
      .orElse(if Config.demo then Some(demoKey()) else None)
      .getOrElse(Nil)

  private def demoKey(): List[(String, Array[Byte])] =
    val f = Paths.get(Config.dataDir, "credentials", "master.key")
    if !Files.exists(f) then
      Files.createDirectories(f.getParent)
      val k = new Array[Byte](32); rnd.nextBytes(k)
      Files.writeString(f, "v1:" + Base64.getEncoder.encodeToString(k) + "\n")
      Try(Files.setPosixFilePermissions(f, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")))
    parseKeys(Files.readString(f).trim)
  private def Try[A](a: => A) = scala.util.Try(a)

  private def current: (String, Array[Byte]) = keys.headOption.getOrElse(throw ToolError("no_master_key",
    "set I2C_MASTER_KEYS (or I2C_MASTER_KEY_FILE) to store secrets"))

  private def aad(tenant: String, name: String) = s"i2c-secret|$tenant|$name".getBytes(UTF_8)

  def seal(tenant: String, name: String, value: String, key: (String, Array[Byte]) = current): (String, Array[Byte], Array[Byte]) =
    val nonce = new Array[Byte](12); rnd.nextBytes(nonce)
    val c = Cipher.getInstance("AES/GCM/NoPadding")
    c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key._2, "AES"), GCMParameterSpec(128, nonce))
    c.updateAAD(aad(tenant, name))
    (key._1, nonce, c.doFinal(value.getBytes(UTF_8)))

  def open(tenant: String, name: String, version: String, nonce: Array[Byte], ct: Array[Byte]): String =
    val key = keys.find(_._1 == version).getOrElse(throw ToolError("master_key_missing", s"secret $name is sealed under key $version, which is not configured"))
    val c = Cipher.getInstance("AES/GCM/NoPadding")
    c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key._2, "AES"), GCMParameterSpec(128, nonce))
    c.updateAAD(aad(tenant, name))
    new String(c.doFinal(ct), UTF_8)

  def put(tenant: String, name: String, value: String, by: String): Unit =
    Platform.migrate()
    if !NamePattern.matches(name) then throw ToolError("bad_name", "secret names are 2-80 characters: a-z, 0-9, . _ -")
    if value.isEmpty || value.length > 16384 then throw ToolError("bad_value", "a secret is 1 to 16384 characters")
    val (v, nonce, ct) = seal(tenant, name, value)
    val existed = Db.use(db => Db.rows(db, "SELECT 1 FROM secrets WHERE tenant_id=? AND name=?", tenant, name)(_.getInt(1)).nonEmpty)
    Db.use { db =>
      val p = db.prepareStatement(
        """INSERT INTO secrets(tenant_id, name, key_version, nonce, ciphertext, created_by) VALUES (?,?,?,?,?,?)
           ON CONFLICT (tenant_id, name) DO UPDATE SET key_version = EXCLUDED.key_version, nonce = EXCLUDED.nonce,
             ciphertext = EXCLUDED.ciphertext, created_by = EXCLUDED.created_by, created_at = now(), rotated_at = NULL""")
      p.setString(1, tenant); p.setString(2, name); p.setString(3, v); p.setBytes(4, nonce); p.setBytes(5, ct); p.setString(6, by)
      p.executeUpdate(); p.close()
    }
    Audit.log(if tenant == "*" then "platform" else tenant, by, if existed then "secret.replaced" else "secret.created", name, ujson.Obj("key_version" -> v))

  /** The value, for a connector about to use it. */
  def get(tenant: String, name: String, purpose: String): Option[String] =
    Platform.migrate()
    val row = Db.use(db => Db.rows(db, "SELECT key_version, nonce, ciphertext FROM secrets WHERE tenant_id=? AND name=?", tenant, name)(r =>
      (r.getString(1), r.getBytes(2), r.getBytes(3)))).headOption
    row.map { (v, n, ct) =>
      Db.use(db => Db.exec(db, "UPDATE secrets SET last_read_at = now() WHERE tenant_id=? AND name=?", tenant, name))
      Audit.log(Db.tenantInScope.getOrElse(if tenant == "*" then "platform" else tenant), s"system:$purpose", "secret.read", name,
        ujson.Obj("purpose" -> purpose, "scope" -> tenant))
      open(tenant, name, v, n, ct)
    }

  /** A tenant's secret, else the platform-wide one of the same name, else the environment variable. */
  def resolve(tenant: String, name: String, env: String, purpose: String): Option[String] =
    get(tenant, name, purpose).orElse(get("*", name, purpose)).orElse(sys.env.get(env).filter(_.nonEmpty))

  def list(tenant: String): List[Info] =
    Platform.migrate()
    Db.use(db => Db.rows(db,
      """SELECT tenant_id, name, key_version, created_by, to_char(created_at,'YYYY-MM-DD HH24:MI'), to_char(rotated_at,'YYYY-MM-DD HH24:MI'),
                to_char(last_read_at,'YYYY-MM-DD HH24:MI') FROM secrets WHERE tenant_id=? ORDER BY name""", tenant)(r =>
      Info(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), Option(r.getString(6)), Option(r.getString(7)))))

  def delete(tenant: String, name: String, by: String): Boolean =
    val n = Db.use(db => Db.exec(db, "DELETE FROM secrets WHERE tenant_id=? AND name=?", tenant, name))
    if n > 0 then Audit.log(if tenant == "*" then "platform" else tenant, by, "secret.deleted", name)
    n > 0

  /** Re-seal every secret under the newest master key. Returns how many were re-sealed. */
  def rotate(by: String): Int =
    Platform.migrate()
    val newest = current
    val rows = Db.use(db => Db.rows(db, "SELECT tenant_id, name, key_version, nonce, ciphertext FROM secrets WHERE key_version <> ?", newest._1)(r =>
      (r.getString(1), r.getString(2), r.getString(3), r.getBytes(4), r.getBytes(5))))
    for (t, n, v, nonce, ct) <- rows do
      val (nv, nn, nct) = seal(t, n, open(t, n, v, nonce, ct), newest)
      Db.use { db =>
        val p = db.prepareStatement("UPDATE secrets SET key_version=?, nonce=?, ciphertext=?, rotated_at=now() WHERE tenant_id=? AND name=? AND key_version=?")
        p.setString(1, nv); p.setBytes(2, nn); p.setBytes(3, nct); p.setString(4, t); p.setString(5, n); p.setString(6, v)
        p.executeUpdate(); p.close()
      }
    if rows.nonEmpty then Audit.log("platform", by, "secret.rotated", newest._1, ujson.Obj("count" -> rows.size))
    rows.size
