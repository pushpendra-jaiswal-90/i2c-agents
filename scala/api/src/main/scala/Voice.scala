package i2c.server

import i2c.api.*
import i2c.agents.Db
import Api.HttpError
import java.util.Base64
import java.net.URI
import java.net.http.{HttpClient,HttpRequest,HttpResponse}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.{ByteBuffer,ByteOrder}
import java.security.MessageDigest
import java.time.Duration
import javax.crypto.Cipher
import javax.crypto.spec.{GCMParameterSpec,SecretKeySpec}
import scala.util.Try

/** Reference-based cloning. The account key and tenant bind the encrypted example to its owner. */
object Voice:
  private val token = sys.env.getOrElse("I2C_VOICE_TOKEN","")
  private val host = sys.env.getOrElse("I2C_VOICE_HOST","127.0.0.1")
  private val enabled = token.matches("[A-Za-z0-9_-]{32,}") && Set("127.0.0.1","host.docker.internal")(host)
  private lazy val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
  private def unavailable = HttpError(503,"voice_offline","Start the local voice worker and check its configuration.")
  private def invalid(msg: String): Nothing = throw HttpError(400,"invalid_voice",msg)
  private def digest(label: String,t: String,auth: String) =
    MessageDigest.getInstance("SHA-256").digest(s"i2c-voice-v1/$label/$t/$auth".getBytes(UTF_8))
  private def owner(t: String,auth: String) = java.util.HexFormat.of().formatHex(digest("owner",t,auth))
  private def key(t: String,auth: String) = SecretKeySpec(digest("sample",t,auth),"AES")
  private def encode(bytes: Array[Byte]) = Base64.getEncoder.encodeToString(bytes)
  private def decode(s: String) = Base64.getDecoder.decode(s)
  private def encrypt(t: String,auth: String,pcm: Array[Byte]) =
    val c = Cipher.getInstance("AES/GCM/NoPadding")
    c.init(Cipher.ENCRYPT_MODE,key(t,auth))
    encode(c.getIV ++ c.doFinal(pcm))
  private def decrypt(t: String,auth: String,data: String) =
    val bytes = decode(data)
    val c = Cipher.getInstance("AES/GCM/NoPadding")
    c.init(Cipher.DECRYPT_MODE,key(t,auth),GCMParameterSpec(128,bytes.take(12)))
    c.doFinal(bytes.drop(12))

  def status(t: String,auth: String) = Db.use { db =>
    VoiceProfile(enabled,Db.rows(db,"SELECT 1 FROM personal_voices WHERE tenant_id=? AND owner_id=?",t,owner(t,auth))(_.getInt(1)).nonEmpty)
  }
  private def change(t: String,actor: String,op: String)(f: java.sql.Connection => Unit) = Db.use { db =>
    db.setAutoCommit(false)
    try
      f(db)
      Db.exec(db,"INSERT INTO audit_log(tenant_id,actor,action) VALUES (?,?,?)",t,actor,"voice."+op)
      db.commit()
      true
    catch
      case e: Throwable => db.rollback(); throw e
  }
  def enroll(t: String,actor: String,auth: String,p: VoiceSample): Boolean =
    if !p.consent then invalid("Confirm this is your voice and consent to its use.")
    if !enabled then throw unavailable
    if p.pcm.length>640000 then invalid("Select at most 10 seconds.")
    val pcm = Try(decode(p.pcm)).getOrElse(invalid("Invalid audio sample."))
    if pcm.length<288000 || pcm.length%2!=0 then invalid("Record 6–10 seconds of clear speech.")
    val samples = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    var audible = 0
    while samples.hasRemaining do
      if math.abs(samples.get().toInt)>128 then audible+=1
    if audible<12000 then invalid("Sample too quiet. Please record again.")
    change(t,actor,"consented") { db =>
      Db.exec(db,"""INSERT INTO personal_voices(tenant_id,owner_id,encrypted_sample) VALUES (?,?,?)
        ON CONFLICT(tenant_id,owner_id) DO UPDATE SET encrypted_sample=excluded.encrypted_sample,consent_at=now()""",
        t,owner(t,auth),encrypt(t,auth,pcm))
    }
  def remove(t: String,actor: String,auth: String): Boolean = change(t,actor,"deleted") { db =>
    Db.exec(db,"DELETE FROM personal_voices WHERE tenant_id=? AND owner_id=?",t,owner(t,auth))
  }

  def preview(t: String,actor: String,auth: String,p: VoicePreview): VoiceAudio =
    if !enabled then throw unavailable
    if !Set("Hindi","English","Hinglish")(p.language) || p.level<1 || p.level>5 then invalid("Choose a language and tone.")
    val encrypted = Db.use { db =>
      if p.invoice.nonEmpty then FollowUpPolicy.check(FollowUpPolicy.current(db,t,p.invoice),p.level)
      Db.rows(db,"SELECT encrypted_sample FROM personal_voices WHERE tenant_id=? AND owner_id=?",t,owner(t,auth))(_.getString(1))
        .headOption.getOrElse(throw HttpError(404,"no_voice","Add your own voice first."))
    }
    val body = ujson.Obj("language"->p.language,"level"->p.level,"pcm"->encode(decrypt(t,auth,encrypted)))
    val req = HttpRequest.newBuilder(URI.create(s"http://$host:18918/preview")).timeout(Duration.ofSeconds(120))
      .header("Authorization","Bearer "+token).header("Content-Type","application/json")
      .POST(HttpRequest.BodyPublishers.ofString(body.render())).build()
    val result = Try(client.send(req,HttpResponse.BodyHandlers.ofString())).getOrElse(throw unavailable)
    if result.statusCode()!=200 then throw unavailable
    val audio = upickle.default.read[VoiceAudio](result.body())
    change(t,actor,"generated") { db =>
      val current = Db.rows(db,"SELECT encrypted_sample FROM personal_voices WHERE tenant_id=? AND owner_id=? FOR UPDATE",t,owner(t,auth))(_.getString(1))
      if !current.contains(encrypted) then throw HttpError(409,"voice_changed","Voice profile changed. Try again.")
      if p.invoice.nonEmpty then FollowUpPolicy.check(FollowUpPolicy.current(db,t,p.invoice),p.level)
    }
    audio
