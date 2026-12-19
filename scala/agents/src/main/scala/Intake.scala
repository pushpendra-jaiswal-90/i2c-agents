package i2c.agents

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.sql.Connection
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Where payments come in from: per-tenant channels (a UPI provider's webhook, a bank's API, SWIFT, an H2H SFTP drop,
  * console uploads) and the signatures each sender uses. The HTTP endpoint and the inbox watcher live in the API
  * service (i2c.server.Intake); this part is shared with the command line (seed, synth, the event simulator). */
object Intake:
  val kinds = List("upi_psp", "bank_api", "swift", "h2h_sftp", "upload", "processor")
  val signatures = List("i2c", "razorpay", "cashfree", "stripe")

  def newSecret(): String =
    val b = new Array[Byte](24); java.security.SecureRandom().nextBytes(b)
    "whsec_" + java.util.HexFormat.of().formatHex(b)

  /** Demo channels for the two seeded tenants, each with its own random secret. */
  def demoChannels(db: Connection): Unit =
    val chans = List(
      ("acme-in", "razorpay", "upi_psp", Some("razorpay"), "razorpay"),
      ("acme-in", "razorpay-va", "bank_api", Some("razorpay-va"), "razorpay"),
      ("acme-in", "cashfree", "upi_psp", Some("cashfree"), "cashfree"),
      ("acme-in", "hdfc-api", "bank_api", Some("bank-api"), "i2c"),
      ("acme-in", "swift", "swift", None, "i2c"),
      ("acme-in", "h2h-sftp", "h2h_sftp", None, "i2c"),
      ("acme-us", "chase-api", "bank_api", Some("bank-api"), "i2c"),
      ("acme-us", "swift", "swift", None, "i2c"),
      ("acme-us", "lockbox-sftp", "h2h_sftp", None, "i2c"))
    for (t, id, kind, profile, sig) <- chans do
      val exists = Db.rows(db, "SELECT 1 FROM tenants WHERE tenant_id=?", t)(_.getInt(1)).nonEmpty
      if exists then
        Db.exec(db, "INSERT INTO intake_channels(tenant_id, channel_id, kind, profile, signature, secret, created_by) VALUES (?,?,?,?,?,?,?) ON CONFLICT DO NOTHING",
          t, id, kind, profile, sig, newSecret(), "system:seed")

  def ensureDemoChannels(): Unit =
    Schema.migrate()
    Db.use { db =>
      val have = Db.rows(db, "SELECT count(*) FROM intake_channels")(_.getInt(1)).head
      if have == 0 then demoChannels(db)
    }

  /** Files already in a tenant's inbox when detection starts (seed, synthetic data, an upgrade) are recorded as a
    * baseline, so the watcher only reacts to payments that arrive afterwards. `cash run` still reads them. */
  def baseline(tenant: String, actor: String): Int =
    Schema.migrate()
    val dir = Path.of(Config.dataDir, "inbox", tenant).toFile
    val files = Option(dir.listFiles()).getOrElse(Array.empty[java.io.File]).filter(_.isFile).sortBy(_.getName)
    val n = Db.use { db =>
      val known = Db.rows(db, "SELECT file_name FROM intake_messages WHERE tenant_id=? AND file_name IS NOT NULL", tenant)(_.getString(1)).toSet
      val fresh = files.filterNot(f => known.contains(f.getName))
      for f <- fresh do
        val bytes = Files.readAllBytes(f.toPath)
        Db.exec(db, "INSERT INTO intake_messages(tenant_id, channel_id, sha256, file_name, bytes, status) VALUES (?,?,?,?,?,'baseline')",
          tenant, "inbox", Hashing.sha256(bytes), f.getName, bytes.length)
      Db.exec(db, """INSERT INTO tenant_settings(tenant_id, baselined_at) VALUES (?, now())
                     ON CONFLICT (tenant_id) DO UPDATE SET baselined_at = now()""", tenant)
      fresh.length
    }
    if n > 0 then Audit.log(tenant, actor, "intake.baseline", "inbox", ujson.Obj("files" -> n,
      "note" -> "files already in the inbox; detection reacts to files that arrive after this"))
    n

  // ---------- signatures ----------
  private def hmac(secret: String, data: Array[Byte]): Array[Byte] =
    val m = Mac.getInstance("HmacSHA256"); m.init(SecretKeySpec(secret.getBytes(UTF_8), "HmacSHA256")); m.doFinal(data)

  /** Headers a sender adds, by scheme:
    *   i2c      X-I2C-Timestamp: unix seconds;  X-I2C-Signature: sha256=hex(HMAC(secret, timestamp + "." + body))
    *   razorpay X-Razorpay-Signature: hex(HMAC(secret, body))
    *   cashfree x-webhook-timestamp; x-webhook-signature: base64(HMAC(secret, timestamp + body))
    *   stripe   Stripe-Signature: t=timestamp,v1=hex(HMAC(secret, timestamp + "." + body)) */
  def sign(scheme: String, secret: String, body: Array[Byte], ts: Long): Map[String, String] = scheme match
    case "stripe" => Map("Stripe-Signature" -> s"t=$ts,v1=${java.util.HexFormat.of().formatHex(hmac(secret, s"$ts.".getBytes(UTF_8) ++ body))}")
    case "razorpay" => Map("X-Razorpay-Signature" -> java.util.HexFormat.of().formatHex(hmac(secret, body)))
    case "cashfree" => Map("x-webhook-timestamp" -> ts.toString,
      "x-webhook-signature" -> java.util.Base64.getEncoder.encodeToString(hmac(secret, ts.toString.getBytes(UTF_8) ++ body)))
    case _ => Map("X-I2C-Timestamp" -> ts.toString,
      "X-I2C-Signature" -> ("sha256=" + java.util.HexFormat.of().formatHex(hmac(secret, s"$ts.".getBytes(UTF_8) ++ body))))

  /** Check a request's signature. Returns None when it is valid, else the reason. Timestamps older or newer than five
    * minutes are refused, so a captured request cannot be replayed later. */
  def verify(scheme: String, secret: String, body: Array[Byte], header: String => Option[String], now: Long): Option[String] =
    def fresh(ts: String) = ts.toLongOption.filter(t => math.abs(now - (if t > 100_000_000_000L then t / 1000 else t)) <= 300)
    def same(a: String, b: String) = java.security.MessageDigest.isEqual(a.getBytes(UTF_8), b.getBytes(UTF_8))
    scheme match
      case "razorpay" =>
        header("X-Razorpay-Signature") match
          case None => Some("missing X-Razorpay-Signature")
          case Some(sig) => if same(sig.trim.toLowerCase, sign("razorpay", secret, body, 0)("X-Razorpay-Signature")) then None else Some("bad signature")
      case "cashfree" =>
        (header("x-webhook-timestamp"), header("x-webhook-signature")) match
          case (Some(ts), Some(sig)) =>
            if fresh(ts).isEmpty then Some("stale or bad timestamp")
            else if same(sig.trim, java.util.Base64.getEncoder.encodeToString(hmac(secret, ts.trim.getBytes(UTF_8) ++ body))) then None else Some("bad signature")
          case _ => Some("missing x-webhook-timestamp or x-webhook-signature")
      case "stripe" =>
        header("Stripe-Signature").map(_.split(',').toList.flatMap(_.split("=", 2) match { case Array(k, v) => Some(k.trim -> v.trim); case _ => None })) match
          case None => Some("missing Stripe-Signature")
          case Some(parts) =>
            parts.find(_._1 == "t").map(_._2).flatMap(fresh) match
              case None => Some("stale or bad timestamp")
              case Some(t) =>
                val want = sign("stripe", secret, body, t)("Stripe-Signature").split("v1=")(1)
                if parts.filter(_._1 == "v1").exists(p => same(p._2.toLowerCase, want)) then None else Some("bad signature")
      case _ =>
        (header("X-I2C-Timestamp"), header("X-I2C-Signature")) match
          case (Some(ts), Some(sig)) =>
            fresh(ts.trim) match
              case None => Some("stale or bad timestamp")
              case Some(t) => if same(sig.trim.toLowerCase, sign("i2c", secret, body, t)("X-I2C-Signature")) then None else Some("bad signature")
          case _ => Some("missing X-I2C-Timestamp or X-I2C-Signature")

  // ---------- simulator ----------
  /** Send a signed test event for an open invoice, the way the provider would: `intake simulate`. */
  def simulate(tenant: String, channel: String, invoice: Option[String], amount: Option[Long], apiUrl: String): Unit =
    Schema.migrate()
    val (kind, profile, scheme, secret) = Db.use(db => Db.rows(db,
      "SELECT kind, profile, signature, secret FROM intake_channels WHERE tenant_id=? AND channel_id=?", tenant, channel)(r =>
      (r.getString(1), Option(r.getString(2)), r.getString(3), r.getString(4)))).headOption
      .getOrElse(sys.error(s"no channel $channel for $tenant"))
    val (inv, cust, ccy, open) = Db.use(db => Db.rows(db,
      s"""SELECT invoice_id, customer_id, currency, open_cents FROM invoices WHERE tenant_id=? AND open_cents > 0
          ${if invoice.isDefined then "AND invoice_id=?" else ""} ORDER BY due_date, invoice_id LIMIT 1""", (tenant :: invoice.toList)*)(r =>
      (r.getString(1), r.getString(2), r.getString(3), r.getLong(4)))).headOption
      .getOrElse(sys.error(s"no open invoice${invoice.map(" " + _).getOrElse("")} for $tenant"))
    val cents = amount.getOrElse(open)
    val vpa = Db.use(db => Db.rows(db, "SELECT value FROM payer_ids WHERE tenant_id=? AND customer_id=? AND kind='vpa' LIMIT 1", tenant, cust)(_.getString(1))).headOption
    val name = Db.use(db => Db.rows(db, "SELECT name FROM customers WHERE customer_id=?", cust)(_.getString(1))).head
    val rnd = scala.util.Random()
    val now = java.time.Instant.now()
    val epoch = now.getEpochSecond
    val today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Kolkata")).toString
    def major = BigDecimal(cents, 2).toString
    val rrn = f"${(100000000000L + rnd.nextLong(899999999999L))}%d"
    val utr = f"HDFCR5${today.replace("-", "")}%s${(10000000L + rnd.nextLong(89999999L))}%d"
    val (body, fileHint) = (profile, kind) match
      case (Some("razorpay"), _) => ujson.Obj("entity" -> "event", "event" -> "payment.captured", "payload" -> ujson.Obj("payment" -> ujson.Obj("entity" -> ujson.Obj(
        "id" -> s"pay_${rnd.alphanumeric.take(14).mkString}", "amount" -> cents, "currency" -> ccy, "status" -> "captured", "method" -> "upi",
        "vpa" -> vpa.getOrElse("payer@okhdfcbank"), "description" -> s"Payment for $inv", "notes" -> ujson.Obj("invoice_id" -> inv, "customer_name" -> name),
        "acquirer_data" -> ujson.Obj("rrn" -> rrn), "created_at" -> epoch)))).render() -> "json"
      case (Some("razorpay-va"), _) => ujson.Obj("event" -> "virtual_account.credited", "payload" -> ujson.Obj(
        "payment" -> ujson.Obj("entity" -> ujson.Obj("created_at" -> epoch)),
        "virtual_account" -> ujson.Obj("entity" -> ujson.Obj("receivers" -> ujson.Arr(ujson.Obj("account_number" -> "2223330000000000")), "description" -> s"$inv", "notes" -> ujson.Obj("invoice_id" -> inv))),
        "bank_transfer" -> ujson.Obj("entity" -> ujson.Obj("mode" -> "NEFT", "utr" -> utr, "amount" -> cents,
          "payer_bank_account" -> ujson.Obj("name" -> name, "account_number" -> "50100000000000", "ifsc" -> "HDFC0000123"))))).render() -> "json"
      case (Some("cashfree"), _) => ujson.Obj("type" -> "PAYMENT_SUCCESS_WEBHOOK", "event_time" -> now.toString, "data" -> ujson.Obj(
        "order" -> ujson.Obj("order_id" -> inv, "order_amount" -> major.toDouble, "order_currency" -> ccy),
        "payment" -> ujson.Obj("cf_payment_id" -> (1000000L + rnd.nextLong(8999999L)).toString, "payment_status" -> "SUCCESS", "payment_amount" -> major.toDouble,
          "payment_currency" -> ccy, "payment_message" -> s"UPI $inv", "payment_time" -> s"${today}T12:00:00+05:30", "bank_reference" -> rrn,
          "payment_group" -> "upi", "payment_method" -> ujson.Obj("upi" -> ujson.Obj("upi_id" -> vpa.getOrElse("payer@ybl")))),
        "customer_details" -> ujson.Obj("customer_name" -> name))).render() -> "json"
      case (Some(_), _) => ujson.Obj("utr" -> utr, "amount" -> major, "currency" -> ccy, "creditDebitFlag" -> "C", "remitterName" -> name,
        "remitterAccount" -> "001234567890", "remitterIfsc" -> "ICIC0000001", "mode" -> (if cents >= 20000000L then "RTGS" else "NEFT"),
        "creditDate" -> today, "narration" -> s"NEFT $inv $name", "remitterReference" -> inv).render() -> "json"
      case (None, _) => // SWIFT: an incoming pacs.008 (CBPR+)
        val uetr = java.util.UUID.randomUUID().toString
        s"""<?xml version="1.0" encoding="UTF-8"?>
<Document xmlns="urn:iso:std:iso:20022:tech:xsd:pacs.008.001.08"><FIToFICstmrCdtTrf>
 <GrpHdr><MsgId>SIM-${uetr.take(8)}</MsgId><CreDtTm>${now.toString.take(19)}</CreDtTm><NbOfTxs>1</NbOfTxs><SttlmInf><SttlmMtd>INDA</SttlmMtd></SttlmInf></GrpHdr>
 <CdtTrfTxInf>
  <PmtId><InstrId>SIM-${uetr.take(8)}</InstrId><EndToEndId>$inv</EndToEndId><UETR>$uetr</UETR></PmtId>
  <IntrBkSttlmAmt Ccy="$ccy">$major</IntrBkSttlmAmt><IntrBkSttlmDt>$today</IntrBkSttlmDt><ChrgBr>SHAR</ChrgBr>
  <Dbtr><Nm>${scala.xml.Utility.escape(name)}</Nm></Dbtr><DbtrAgt><FinInstnId><BICFI>COBADEFF</BICFI></FinInstnId></DbtrAgt>
  <RmtInf><Ustrd>$inv</Ustrd></RmtInf>
 </CdtTrfTxInf></FIToFICstmrCdtTrf></Document>""" -> "xml"
    val bytes = body.getBytes(UTF_8)
    val headers = sign(scheme, secret, bytes, epoch)
    val req = HttpRequest.newBuilder(URI.create(s"${apiUrl.stripSuffix("/")}/api/intake/$tenant/$channel"))
      .header("Content-Type", if fileHint == "xml" then "application/xml" else "application/json")
      .POST(HttpRequest.BodyPublishers.ofByteArray(bytes))
    headers.foreach((k, v) => req.header(k, v))
    val res = HttpClient.newHttpClient().send(req.build(), HttpResponse.BodyHandlers.ofString())
    println(s"sent $channel event for $inv (${Explain.money(cents, ccy)}) -> HTTP ${res.statusCode()}")
    println(res.body())
