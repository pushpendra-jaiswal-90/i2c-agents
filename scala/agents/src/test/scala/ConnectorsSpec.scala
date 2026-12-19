package i2c.agents

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.common.config.keys.KeyUtils
import scala.jdk.CollectionConverters.*

/** Connectors against local stand-ins for the real systems: an SFTP server (Apache MINA), a bank API with OAuth2, the
  * WhatsApp Cloud API. Needs Postgres with the demo seed and I2C_MASTER_KEYS (or I2C_DEMO=true) for the secrets. */
class ConnectorsSpec extends munit.FunSuite:
  val tenant = "acme-in"
  def ready = scala.util.Try(Db.use(db => Db.rows(db, "SELECT 1 FROM tenants WHERE tenant_id=?", tenant)(_.getInt(1)).nonEmpty)).getOrElse(false) &&
    scala.util.Try(Secrets.keys.nonEmpty).getOrElse(false)
  val run = java.util.UUID.randomUUID().toString.take(6)

  /** Leave the demo tenant as it was: drop what these tests created (the audit log keeps its record of it). */
  override def afterAll(): Unit =
    if ready then Db.use { db =>
      Db.exec(db, "DELETE FROM connector_files WHERE tenant_id=? AND connector_id IN (SELECT connector_id FROM connectors WHERE tenant_id=? AND created_by='test')", tenant, tenant)
      Db.exec(db, "DELETE FROM connectors WHERE tenant_id=? AND created_by='test'", tenant)
      Db.exec(db, "DELETE FROM secrets WHERE tenant_id=? AND created_by='test'", tenant)
      Db.exec(db, "DELETE FROM outbound_messages WHERE tenant_id=? AND customer_id='KIR-001' AND recipient='+91 98000 00001'", tenant)
      Db.exec(db, "DELETE FROM memory_facts WHERE tenant_id=? AND source='test'", tenant)
    }

  test("bank SFTP: statements in, payment files out, host key pinned"):
    assume(ready, "no database, seed or master key")
    val root = Files.createTempDirectory("bank-sftp")
    Files.createDirectories(root.resolve("outgoing")); Files.createDirectories(root.resolve("incoming"))
    Files.writeString(root.resolve("outgoing").resolve(s"stmt-$run.csv"), "Date,Narration,Ref,Deposit\n19/12/26,NEFT TEST,REF1,100.00\n")
    val sshd = SshServer.setUpDefaultServer()
    sshd.setHost("127.0.0.1"); sshd.setPort(0)
    sshd.setKeyPairProvider(SimpleGeneratorHostKeyProvider(Files.createTempDirectory("hostkey").resolve("key.ser")))
    sshd.setPasswordAuthenticator((u, p, _) => u == "acme" && p == "s3cret-sftp-pw")
    sshd.setSubsystemFactories(java.util.List.of(SftpSubsystemFactory()))
    sshd.setFileSystemFactory(VirtualFileSystemFactory(root))
    sshd.start()
    try
      val fp = KeyUtils.getFingerPrint(org.apache.sshd.common.digest.BuiltinDigests.sha256, sshd.getKeyPairProvider.loadKeys(null).iterator().next().getPublic)
      Secrets.put(tenant, s"sftp-pw-$run", "s3cret-sftp-pw", "test")
      val outbox = Path.of(Config.dataDir, "outbox", tenant, "bank"); Files.createDirectories(outbox)
      Files.writeString(outbox.resolve(s"pain001-$run.xml"), "<Document/>")
      val cfg = ujson.Obj("host" -> "127.0.0.1", "port" -> sshd.getPort.toString, "user" -> "acme", "password_secret" -> s"sftp-pw-$run", "host_key_sha256" -> fp)
      Connectors.put(tenant, s"sftp-$run", "bank_sftp", "live", cfg, "test")
      val r = Connectors.run(tenant, s"sftp-$run", "test")
      assert(r.startsWith("live: 1 statement file(s) in"), r)
      assert(Files.exists(Path.of(Config.dataDir, "inbox", tenant, s"stmt-$run.csv")))
      assert(Files.exists(root.resolve("incoming").resolve(s"pain001-$run.xml")))
      // the same files are not fetched or sent twice
      assert(Connectors.run(tenant, s"sftp-$run", "test").startsWith("live: 0 statement file(s) in, 0"))
      // a different host key (a man in the middle) is refused
      cfg("host_key_sha256") = "SHA256:" + "A" * 43
      Connectors.put(tenant, s"sftp-$run", "bank_sftp", "live", cfg, "test")
      intercept[ToolError](Connectors.run(tenant, s"sftp-$run", "test"))
      // credentials in config are refused
      intercept[ToolError](Connectors.put(tenant, s"sftp2-$run", "bank_sftp", "sandbox", ujson.Obj("password" -> "x"), "test"))
    finally
      sshd.stop(true)
      Files.deleteIfExists(Path.of(Config.dataDir, "inbox", tenant, s"stmt-$run.csv"))
      Files.deleteIfExists(Path.of(Config.dataDir, "outbox", tenant, "bank", s"pain001-$run.xml"))

  test("bank API (OAuth2) and WhatsApp against local stand-ins; legal hold suppresses"):
    assume(ready, "no database, seed or master key")
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    def reply(ex: com.sun.net.httpserver.HttpExchange, st: Int, b: String) =
      val bytes = b.getBytes(UTF_8); ex.sendResponseHeaders(st, bytes.length); ex.getResponseBody.write(bytes); ex.close()
    var sentTo = ""
    server.createContext("/oauth/token", ex => {
      val form = String(ex.getRequestBody.readAllBytes(), UTF_8)
      if form.contains("client_secret=bank-client-secret") then reply(ex, 200, """{"access_token":"tok-1","token_type":"Bearer"}""") else reply(ex, 401, "{}")
    })
    server.createContext("/v1/transactions", ex =>
      if ex.getRequestHeaders.getFirst("Authorization") == "Bearer tok-1" then
        reply(ex, 200, s"""{"data":[{"creditDebitFlag":"C","utr":"API$run","amount":"1000.00","currency":"INR","remitterName":"KIRANA","narration":"NEFT","creditDate":"2026-12-19","mode":"NEFT"}]}""")
      else reply(ex, 401, "{}"))
    server.createContext("/v23.0/1234/messages", ex => {
      sentTo = ujson.read(String(ex.getRequestBody.readAllBytes(), UTF_8))("to").str
      reply(ex, 200, """{"messages":[{"id":"wamid.TEST"}]}""")
    })
    server.start()
    val base = s"http://127.0.0.1:${server.getAddress.getPort}"
    try
      Secrets.put(tenant, s"bank-client-$run", "bank-client-secret", "test")
      Connectors.put(tenant, s"api-$run", "bank_api", "live", ujson.Obj("base_url" -> s"$base/v1", "token_url" -> s"$base/oauth/token",
        "client_id" -> "acme", "client_secret_secret" -> s"bank-client-$run", "items_field" -> "data"), "test")
      val r = Connectors.run(tenant, s"api-$run", "test")
      assert(r.startsWith("1 credit(s) saved"), r)
      Secrets.put(tenant, s"wa-$run", "wa-token", "test")
      Connectors.put(tenant, "whatsapp", "whatsapp", "live", ujson.Obj("base_url" -> s"$base/v23.0", "phone_number_id" -> "1234", "token_secret" -> s"wa-$run"), "test")
      val sent = Connectors.Messaging.send(tenant, "whatsapp", Some("KIR-001"), "+91 98000 00001", "Invoice INV-IN-1014 is due", Some("payment_reminder"), "test")
      assertEquals(sent("status").str, "sent"); assertEquals(sentTo, "919800000001")
      // legal hold: nothing leaves
      val f = Memory.suggest(tenant, "KIR-001", "legal_hold", "yes", "test-a", "test")
      Memory.decide(tenant, f.id, "test-b", approve = true)
      sentTo = ""
      assertEquals(Connectors.Messaging.send(tenant, "whatsapp", Some("KIR-001"), "+91 98000 00001", "hello", None, "test")("status").str, "suppressed_legal_hold")
      assertEquals(sentTo, "")
      val off = Memory.suggest(tenant, "KIR-001", "legal_hold", "no", "test-a", "test")
      Memory.decide(tenant, off.id, "test-b", approve = true)
    finally
      server.stop(0)
      Connectors.setEnabled(tenant, "whatsapp", false, "test")

  test("SAP journal request is well formed and each entry balances"):
    val csv = "BUKRS;BLDAT;BUDAT;BLART;WAERS;XBLNR;BELNR;BSCHL;HKONT_OR_KUNNR;WRBTR;ZUONR;SGTXT\n" +
      "ACME;2026-12-19;2026-12-19;DZ;INR;UTR1;0000000001;40;113100;1180.00;UTR1;Receipt\n" +
      "ACME;2026-12-19;2026-12-19;DZ;INR;UTR1;0000000001;15;KIR-001;1000.00;INV-1;Clear INV-1\n" +
      "ACME;2026-12-19;2026-12-19;DZ;INR;UTR1;0000000001;15;KIR-001;180.00;INV-2;Clear <INV-2> & co\n"
    val xml = Connectors.Sap.requestXml(tenant, java.time.LocalDate.of(2026, 12, 19), csv, "1000", "DZ", "I2C")
    val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(java.io.ByteArrayInputStream(xml.getBytes(UTF_8)))
    val amounts = doc.getElementsByTagName("AmountInTransactionCurrency")
    val sum = (0 until amounts.getLength).map(i => BigDecimal(amounts.item(i).getTextContent)).sum
    assertEquals(sum, BigDecimal(0))
    assertEquals(doc.getElementsByTagName("DebtorItem").getLength, 2)
