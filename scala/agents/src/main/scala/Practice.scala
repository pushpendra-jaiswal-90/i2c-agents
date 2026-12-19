package i2c.agents

import java.time.LocalDate
import java.util.UUID

/** The practice edition: fees, bank receipts, follow-up and TDS for chartered accountants, company secretaries and law
  * firms. No model and no setup: a rule-based matcher that records only certain matches, reminder text the firm
  * copies and sends itself, Form 26AS against the TDS in the books, and write-off by a partner only.
  *
  * Indian rules: GST 18% on professional fees, TDS 10% under section 194J on the fee (not the GST). A bill is settled
  * when received cash plus TDS covers it within one rupee. All amounts in paise. */
object Practice:
  val gstBps = 1800
  val tdsBps = 1000
  val tolerance = 100L // one rupee
  val services = List("audit", "tax_return", "gst_filing", "roc_filing", "advisory", "legal_opinion", "litigation", "retainer", "other")

  private def q[T](sql: String, ps: Any*)(f: java.sql.ResultSet => T): List[T] = Db.use(db => Db.rows(db, sql, ps*)(f))
  private def exec(sql: String, ps: Any*): Int = Db.use(db => Db.exec(db, sql, ps*))

  // ---------- clients ----------
  final case class Client(id: String, name: String, pan: Option[String], gstin: Option[String], email: Option[String], phone: Option[String],
                          payerNames: List[String], deductsTds: Boolean)
  def clients(tenant: String): List[Client] =
    Platform.migrate()
    q("SELECT client_id, name, pan, gstin, email, phone, payer_names, deducts_tds FROM practice_clients WHERE tenant_id=? ORDER BY name", tenant)(r =>
      Client(r.getString(1), r.getString(2), Option(r.getString(3)), Option(r.getString(4)), Option(r.getString(5)), Option(r.getString(6)),
        r.getArray(7).getArray.asInstanceOf[Array[String]].toList, r.getBoolean(8)))

  def addClient(tenant: String, name: String, pan: Option[String], gstin: Option[String], email: Option[String], phone: Option[String], deductsTds: Boolean, by: String): Client =
    Platform.migrate()
    if name.trim.length < 2 then throw ToolError("invalid_name", "a client needs a name")
    pan.filter(_.nonEmpty).foreach(p => if !p.toUpperCase.matches("[A-Z]{5}[0-9]{4}[A-Z]") then throw ToolError("invalid_pan", s"$p is not a PAN"))
    val id = s"CL-${tenant.take(6).toUpperCase}-${UUID.randomUUID().toString.take(6).toUpperCase}"
    exec("INSERT INTO practice_clients(client_id, tenant_id, name, pan, gstin, email, phone, deducts_tds) VALUES (?,?,?,?,?,?,?,?)",
      id, tenant, name.trim, pan.map(_.toUpperCase).filter(_.nonEmpty), gstin.filter(_.nonEmpty), email.filter(_.nonEmpty), phone.filter(_.nonEmpty), deductsTds)
    Audit.log(tenant, by, "practice.client_added", id, ujson.Obj("name" -> name.trim))
    clients(tenant).find(_.id == id).get

  // ---------- bills ----------
  final case class Bill(id: String, client: String, clientName: String, service: String, billDate: LocalDate, dueDate: LocalDate, fee: Long, gst: Long,
                        tdsExpected: Long, received: Long, tdsBooked: Long, writtenOff: Long, status: String):
    def total: Long = fee + gst
    def outstanding: Long = math.max(0L, total - received - tdsBooked - writtenOff)
    /** Cash the client should still send, if they deduct the expected TDS. */
    def cashDue: Long = math.max(0L, total - tdsExpected - received - writtenOff)
    def daysLate(today: LocalDate): Long = java.time.temporal.ChronoUnit.DAYS.between(dueDate, today)

  private val billCols = """b.bill_id, b.client_id, c.name, b.service, b.bill_date, b.due_date, b.fee_paise, b.gst_paise, b.tds_expected_paise, b.received_paise,
                            b.tds_booked_paise, b.written_off_paise, b.status"""
  private def bill(r: java.sql.ResultSet) = Bill(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getObject(5, classOf[LocalDate]),
    r.getObject(6, classOf[LocalDate]), r.getLong(7), r.getLong(8), r.getLong(9), r.getLong(10), r.getLong(11), r.getLong(12), r.getString(13))

  def bills(tenant: String, status: Option[String] = None, client: Option[String] = None): List[Bill] =
    Platform.migrate()
    q(s"SELECT $billCols FROM practice_bills b JOIN practice_clients c USING (client_id) WHERE b.tenant_id=? AND (?::text IS NULL OR b.status=?) AND (?::text IS NULL OR b.client_id=?) ORDER BY b.due_date, b.bill_id",
      tenant, status, status, client, client)(bill)

  def raiseBill(tenant: String, clientId: String, service: String, fee: Long, billDate: LocalDate, termsDays: Int, by: String): Bill =
    val c = clients(tenant).find(_.id == clientId).getOrElse(throw ToolError("unknown_client", s"no client $clientId"))
    if !services.contains(service) then throw ToolError("invalid_service", s"service is one of ${services.mkString(", ")}")
    if fee <= 0 then throw ToolError("invalid_amount", "the fee must be positive")
    if termsDays < 0 || termsDays > 180 then throw ToolError("invalid_terms", "terms are 0 to 180 days")
    val n = q("SELECT count(*) FROM practice_bills WHERE tenant_id=?", tenant)(_.getInt(1)).head + 1
    val id = f"${tenant.take(4).toUpperCase}/${billDate.getYear % 100}%02d-${(billDate.getYear + 1) % 100}%02d/$n%04d"
    val gst = fee * gstBps / 10000
    val tds = if c.deductsTds then fee * tdsBps / 10000 else 0L
    exec("INSERT INTO practice_bills(bill_id, tenant_id, client_id, service, bill_date, due_date, fee_paise, gst_paise, tds_expected_paise) VALUES (?,?,?,?,?,?,?,?,?)",
      id, tenant, clientId, service, billDate, billDate.plusDays(termsDays), fee, gst, tds)
    Audit.log(tenant, by, "practice.bill_raised", id, ujson.Obj("client_id" -> clientId, "fee_paise" -> fee, "gst_paise" -> gst, "tds_expected_paise" -> tds))
    bills(tenant).find(_.id == id).get

  // ---------- receipts ----------
  final case class Receipt(id: String, valueDate: LocalDate, amount: Long, narration: String, bankRef: Option[String], client: Option[String], status: String, reason: Option[String])
  def receipts(tenant: String, status: Option[String] = None): List[Receipt] =
    Platform.migrate()
    q("SELECT receipt_id, value_date, amount_paise, narration, bank_ref, client_id, status, reason FROM practice_receipts WHERE tenant_id=? AND (?::text IS NULL OR status=?) ORDER BY value_date DESC, receipt_id",
      tenant, status, status)(r => Receipt(r.getString(1), r.getObject(2, classOf[LocalDate]), r.getLong(3), r.getString(4), Option(r.getString(5)), Option(r.getString(6)), r.getString(7), Option(r.getString(8))))

  private def norm(s: String) = s.toUpperCase.replaceAll("[^A-Z0-9 ]", " ").replaceAll("\\b(PVT|PRIVATE|LTD|LIMITED|LLP|AND|CO|THE|M S|MS)\\b", " ").replaceAll("\\s+", " ").trim

  /** Which client sent this? A learned payer name, or every significant word of the client's name in the narration. */
  def clientFor(cs: List[Client], narration: String): Option[Client] =
    val n = norm(narration)
    val learned = cs.filter(_.payerNames.exists(p => n.contains(norm(p))))
    if learned.size == 1 then return learned.headOption
    val byName = cs.filter { c => val words = norm(c.name).split(' ').filter(_.length >= 3); words.nonEmpty && words.forall(w => n.contains(w)) }
    if byName.size == 1 then byName.headOption else None

  /** Bills a credit certainly settles: a bill number in the narration with a matching amount, or one combination of up
    * to three open bills whose cash due (or total, when the client paid without TDS) equals the amount within a rupee. */
  def certainMatch(open: List[Bill], amount: Long, narration: String): Option[List[(Bill, Long, Long)]] =
    def withTds(b: Bill) = (b, b.cashDue, math.max(0L, b.tdsExpected - b.tdsBooked))
    def without(b: Bill) = (b, b.outstanding, 0L)
    val n = narration.toUpperCase.replace(" ", "")
    val quoted = open.filter(b => n.contains(b.id.toUpperCase.replace(" ", "")) || n.contains(b.id.split('/').last))
    for b <- quoted do
      if math.abs(b.cashDue - amount) <= tolerance then return Some(List(withTds(b)))
      if math.abs(b.outstanding - amount) <= tolerance then return Some(List(without(b)))
    val combos = (1 to math.min(3, open.size)).iterator.flatMap(k => open.combinations(k)).take(5000).toList
    val hits = combos.flatMap { combo =>
      List(Option.when(math.abs(combo.map(_.cashDue).sum - amount) <= tolerance)(combo.map(withTds)),
        Option.when(math.abs(combo.map(_.outstanding).sum - amount) <= tolerance && combo.exists(_.tdsExpected > 0))(combo.map(without))).flatten
    }
    if hits.size == 1 then hits.headOption else None // two ways to explain it is not certain

  /** Import a bank statement (any format the bank-remittance server reads: Indian bank CSV, camt.053, MT940 ...). */
  def importStatement(tenant: String, fileName: String, content: String, by: String): ujson.Obj =
    Platform.migrate()
    val parsed = Mcp("payment-intake", s"practice-${UUID.randomUUID().toString.take(8)}", tenant).call("bank-remittance", "parse_statement",
      ujson.Obj("format" -> "auto", "content" -> content))
    val credits = parsed("items").arr.filter(_("direction").str == "CRDT").toList
    val cs = clients(tenant)
    var recorded = 0; var review = 0; var advances = 0; var dup = 0
    for t <- credits do
      val amount = t("amount_cents").num.toLong
      val narration = (t.obj.get("counterparty_name").flatMap(_.strOpt).getOrElse("") + " " + t("narrative").str).trim
      val ref = t.obj.get("utr").flatMap(_.strOpt).getOrElse(t("bank_ref").str)
      val date = LocalDate.parse(t("value_date").str.take(10))
      val id = s"RC-${UUID.randomUUID().toString.take(8)}"
      val inserted = exec("INSERT INTO practice_receipts(receipt_id, tenant_id, value_date, amount_paise, narration, bank_ref, file_name, status) VALUES (?,?,?,?,?,?,?,'needs_review') ON CONFLICT DO NOTHING",
        id, tenant, date, amount, narration, ref, fileName)
      if inserted == 0 then dup += 1
      else
        val client = clientFor(cs, narration)
        client match
          case None => exec("UPDATE practice_receipts SET reason='payer not recognised' WHERE receipt_id=?", id); review += 1
          case Some(c) =>
            val open = bills(tenant, Some("open"), Some(c.id))
            certainMatch(open, amount, narration) match
              case Some(allocs) =>
                allocate(tenant, id, c.id, allocs.map((b, cash, tds) => (b.id, cash, tds)), "agent:practice-matcher", fix = amount)
                recorded += 1
              case None if open.isEmpty =>
                exec("UPDATE practice_receipts SET client_id=?, status='advance', reason='no open bill: held as an advance' WHERE receipt_id=?", c.id, id); advances += 1
              case None =>
                exec("UPDATE practice_receipts SET client_id=?, reason='client known, bills not certain' WHERE receipt_id=?", c.id, id); review += 1
    Audit.log(tenant, by, "practice.statement_imported", fileName, ujson.Obj("credits" -> credits.size, "recorded" -> recorded, "to_check" -> review, "advances" -> advances, "duplicates" -> dup))
    ujson.Obj("credits" -> credits.size, "recorded" -> recorded, "toCheck" -> review, "advances" -> advances, "duplicates" -> dup)

  /** Record a receipt against bills: cash and TDS per bill. `fix` is the receipt amount the cash must add up to. */
  def allocate(tenant: String, receiptId: String, clientId: String, allocs: List[(String, Long, Long)], by: String, fix: Long = -1): Unit =
    val r = receipts(tenant).find(_.id == receiptId).getOrElse(throw ToolError("not_found", s"no receipt $receiptId"))
    if r.status == "recorded" then throw ToolError("already_recorded", s"$receiptId is already recorded")
    val amount = if fix >= 0 then fix else r.amount
    val cash = allocs.map(_._2).sum
    if cash > amount then throw ToolError("over_allocated", s"allocations of $cash exceed the receipt of $amount")
    val bs = bills(tenant, None, Some(clientId)).map(b => b.id -> b).toMap
    for (bid, c, t) <- allocs do
      val b = bs.getOrElse(bid, throw ToolError("unknown_bill", s"$bid is not a bill of $clientId"))
      if c < 0 || t < 0 then throw ToolError("invalid_amount", "amounts cannot be negative")
      if c + t > b.outstanding + tolerance then throw ToolError("over_allocated", s"$bid has ${b.outstanding} outstanding")
    Db.use { db =>
      db.setAutoCommit(false)
      try
        for (bid, c, t) <- allocs do
          Db.exec(db, "INSERT INTO practice_allocations(tenant_id, receipt_id, bill_id, cash_paise, tds_paise, by_whom) VALUES (?,?,?,?,?,?)", tenant, receiptId, bid, c, t, by)
          Db.exec(db, """UPDATE practice_bills SET received_paise = received_paise + ?, tds_booked_paise = tds_booked_paise + ?,
                         status = CASE WHEN fee_paise + gst_paise - (received_paise + ?) - (tds_booked_paise + ?) - written_off_paise <= ? THEN 'paid' ELSE status END WHERE bill_id=?""",
            c, t, c, t, tolerance, bid)
        val left = amount - cash
        Db.exec(db, "UPDATE practice_receipts SET client_id=?, status=?, reason=? WHERE receipt_id=?", clientId,
          if left > tolerance then "advance" else "recorded", if left > tolerance then s"$left paise held as an advance" else null, receiptId)
        // learn the payer name the bank used, so the next receipt is recognised
        if !by.startsWith("agent:") then
          val payer = r.narration.split("\\s+").take(4).mkString(" ")
          Db.exec(db, "UPDATE practice_clients SET payer_names = array_append(payer_names, ?) WHERE client_id=? AND NOT (? = ANY(payer_names))", payer, clientId, payer)
        db.commit()
      catch case e: Exception => { db.rollback(); throw e }
    }
    Audit.log(tenant, by, "practice.receipt_recorded", receiptId, ujson.Obj("client_id" -> clientId,
      "allocations" -> ujson.Arr.from(allocs.map((b, c, t) => ujson.Obj("bill_id" -> b, "cash_paise" -> c, "tds_paise" -> t)))))

  /** Partner only (checked by the API): write off what is left of a bill. */
  def writeOff(tenant: String, billId: String, reason: String, by: String): Bill =
    val b = bills(tenant).find(_.id == billId).getOrElse(throw ToolError("not_found", s"no bill $billId"))
    if b.status != "open" then throw ToolError("not_open", s"$billId is ${b.status}")
    if reason.trim.length < 5 then throw ToolError("reason_required", "say why it is written off")
    exec("UPDATE practice_bills SET written_off_paise = written_off_paise + ?, status='written_off' WHERE bill_id=?", b.outstanding, billId)
    Audit.log(tenant, by, "practice.written_off", billId, ujson.Obj("amount_paise" -> b.outstanding, "reason" -> reason.trim))
    bills(tenant).find(_.id == billId).get

  // ---------- follow up ----------
  def tone(daysLate: Long): String = if daysLate <= 15 then "gentle" else if daysLate <= 45 then "firm" else "final"

  def reminderText(firm: String, c: Client, bs: List[Bill], t: String): String =
    val lines = bs.map(b => s"  ${b.id} dated ${b.billDate} for ${Explain.money(b.total, "INR")}, balance ${Explain.money(b.cashDue, "INR")} after TDS").mkString("\n")
    val total = Explain.money(bs.map(_.cashDue).sum, "INR")
    val opening = t match
      case "gentle" => s"Dear ${c.name},\n\nA friendly reminder that the following bill(s) from $firm are now due:"
      case "firm" => s"Dear ${c.name},\n\nOur records show the following bill(s) from $firm are overdue:"
      case _ => s"Dear ${c.name},\n\nDespite earlier reminders, the following bill(s) from $firm remain unpaid:"
    val close = t match
      case "gentle" => s"Kindly arrange payment of $total at your convenience. If already paid, please ignore this note."
      case "firm" => s"Please arrange payment of $total this week, or let us know if anything is holding it up."
      case _ => s"Please pay $total within seven days, or call us so we can agree a date."
    s"$opening\n\n$lines\n\n$close\n\nIf you deducted TDS, please share the TDS certificate (Form 16A) so we can reconcile it.\n\nRegards,\n$firm"

  def followUps(tenant: String, today: LocalDate = LocalDate.now()): List[ujson.Obj] =
    val firm = q("SELECT name FROM tenants WHERE tenant_id=?", tenant)(_.getString(1)).headOption.getOrElse(tenant)
    val cs = clients(tenant).map(c => c.id -> c).toMap
    breakPromises(tenant, today)
    val promised = q("SELECT client_id, max(promised_date)::text FROM practice_promises WHERE tenant_id=? AND status='open' GROUP BY 1", tenant)(r => r.getString(1) -> r.getString(2)).toMap
    val contacts = q("""SELECT r.client_id,count(*),max(r.at)>now()-interval '24 hours'
      FROM practice_reminders r WHERE r.tenant_id=? AND r.sent AND EXISTS (
      SELECT 1 FROM practice_bills b WHERE b.tenant_id=r.tenant_id AND b.client_id=r.client_id
      AND b.bill_id=ANY(r.bills) AND b.status='open' AND b.due_date<?)
      GROUP BY r.client_id""",tenant,today)(r => r.getString(1) -> (r.getInt(2),r.getBoolean(3))).toMap
    val last = q("SELECT client_id, to_char(max(at),'YYYY-MM-DD') FROM practice_reminders WHERE tenant_id=? AND sent GROUP BY 1", tenant)(r => r.getString(1) -> r.getString(2)).toMap
    bills(tenant, Some("open")).filter(_.daysLate(today) > 0).groupBy(_.client).toList.flatMap { (cid, bs) =>
      cs.get(cid).map { c =>
        val worst = bs.map(_.daysLate(today)).max
        val (count,recent) = contacts.getOrElse(cid,(0,false))
        val t = if count==0 then "gentle" else if count<3 && worst>15 then "firm" else tone(worst)
        ujson.Obj("clientId" -> cid, "client" -> c.name, "bills" -> ujson.Arr.from(bs.map(b => ujson.Str(b.id))), "dueCents" -> bs.map(_.cashDue).sum,
          "daysLate" -> worst, "tone" -> t, "text" -> reminderText(firm, c, bs, t), "email" -> c.email.getOrElse(""), "phone" -> c.phone.getOrElse(""),
          "promised" -> promised.get(cid).map(ujson.Str(_)).getOrElse(ujson.Null), "lastReminder" -> last.get(cid).map(ujson.Str(_)).getOrElse(ujson.Null),
          "count" -> count, "recent" -> recent, "paused" -> (promised.contains(cid) || recent))
      }
    }.sortBy(o => -o("daysLate").num)

  def confirmReminder(tenant: String, client: String, toneUsed: String, text: String, by: String): Unit =
    val row = followUps(tenant).find(_("clientId").str==client).getOrElse(throw ToolError("not_found","No outstanding bills"))
    if row("paused").bool || row("tone").str!=toneUsed || row("text").str!=text then
      throw ToolError("stale","Refresh the follow-up before confirming.")
    val ids = row("bills").arr.map(_.str).toList
    val placeholders = ids.map(_ => "?").mkString(",")
    exec(s"""INSERT INTO practice_reminders(tenant_id,client_id,bills,tone,text,copied_by,sent)
          VALUES (?,?,ARRAY[$placeholders]::text[],?,?,?,true)""",(List(tenant,client) ++ ids ++ List(toneUsed,text,by))*)
    Audit.log(tenant,by,"practice.reminder_sent",client,ujson.Obj("tone" -> toneUsed))

  /** The firm copied the text to send it itself: log it. */
  def logReminder(tenant: String, clientId: String, toneUsed: String, text: String, by: String): Unit =
    val bs = bills(tenant, Some("open"), Some(clientId)).map(_.id)
    exec("INSERT INTO practice_reminders(tenant_id, client_id, bills, tone, text, copied_by) VALUES (?,?,?::text[],?,?,?)", tenant, clientId, "{" + bs.map("\"" + _ + "\"").mkString(",") + "}", toneUsed, text, by)
    Audit.log(tenant, by, "practice.reminder_copied", clientId, ujson.Obj("tone" -> toneUsed, "bills" -> ujson.Arr.from(bs.map(ujson.Str(_)))))

  def promise(tenant: String, clientId: String, date: LocalDate, amount: Long, note: Option[String], by: String): Unit =
    if date.isBefore(LocalDate.now()) then throw ToolError("invalid_date", "a promise is for today or later")
    exec("INSERT INTO practice_promises(tenant_id, client_id, promised_date, amount_paise, note, by_whom) VALUES (?,?,?,?,?,?)", tenant, clientId, date, amount, note.orNull, by)
    Audit.log(tenant, by, "practice.promise_recorded", clientId, ujson.Obj("date" -> date.toString, "amount_paise" -> amount))

  /** A promise is kept when cash arrived by its date; broken two days after the date otherwise. */
  def breakPromises(tenant: String, today: LocalDate): Unit =
    exec("""UPDATE practice_promises p SET status = CASE WHEN EXISTS (SELECT 1 FROM practice_receipts r WHERE r.tenant_id=p.tenant_id AND r.client_id=p.client_id
              AND r.value_date BETWEEN p.at::date AND p.promised_date + 2) THEN 'kept' ELSE 'broken' END
            WHERE tenant_id=? AND status='open' AND promised_date + 2 < ?""", tenant, today)

  // ---------- TDS: Form 26AS ----------
  def quarterOf(d: LocalDate): String =
    val fyStart = if d.getMonthValue >= 4 then d.getYear else d.getYear - 1
    val qn = d.getMonthValue match { case 4 | 5 | 6 => 1; case 7 | 8 | 9 => 2; case 10 | 11 | 12 => 3; case _ => 4 }
    f"FY$fyStart-${(fyStart + 1) % 100}%02d Q$qn"

  /** Form 26AS: the TRACES text download (caret-separated, Part A rows) or a simple CSV with
    * deductor_tan, deductor_name, section, transaction_date, amount_paid, tds_deposited. */
  def parse26AS(content: String): List[(String, String, String, LocalDate, Long, Long)] =
    def rupees(s: String) = (BigDecimal(s.trim.replace(",", "")) * 100).toLongExact
    def date(s: String) =
      val t = s.trim
      scala.util.Try(LocalDate.parse(t)).orElse(scala.util.Try(LocalDate.parse(t, java.time.format.DateTimeFormatter.ofPattern("dd-MMM-yyyy", java.util.Locale.ENGLISH))))
        .orElse(scala.util.Try(LocalDate.parse(t, java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy")))).get
    val lines = content.linesIterator.map(_.trim).filter(_.nonEmpty).toList
    if lines.exists(_.contains("^")) then
      // TRACES text: deductor summary rows "<sr>^<name>^<TAN>^..." followed by transaction rows "^<sr>^<section>^<date>^<status>^<booking date>^<remarks>^<amount paid>^<tax deducted>^<tds deposited>"
      var current: Option[(String, String)] = None
      lines.flatMap { l =>
        val f = l.split("\\^", -1).map(_.trim)
        val tanAt = f.indexWhere(_.matches("[A-Z]{4}[0-9]{5}[A-Z]"))
        if tanAt > 0 then { current = Some((f(tanAt), f(tanAt - 1))); None }
        else
          val sec = f.indexWhere(_.matches("19[0-9][A-Z]{0,2}|194[A-Z]{1,2}|192|193|195"))
          (current, sec) match
            case (Some((tan, name)), s) if s >= 0 && f.length > s + 7 =>
              scala.util.Try((tan, name, f(s), date(f(s + 1)), rupees(f(s + 5)), rupees(f(s + 7)))).toOption
            case _ => None
      }
    else
      lines.drop(if lines.head.toLowerCase.contains("tan") then 1 else 0).flatMap { l =>
        val f = l.split(",").map(_.trim.stripPrefix("\"").stripSuffix("\""))
        if f.length < 6 then None else scala.util.Try((f(0).toUpperCase, f(1), f(2), date(f(3)), rupees(f(4)), rupees(f(5)))).toOption
      }

  def import26AS(tenant: String, fileName: String, content: String, by: String): ujson.Obj =
    Platform.migrate()
    val rows = parse26AS(content)
    if rows.isEmpty then throw ToolError("unreadable", "no Form 26AS rows found: use the TRACES text download or the CSV layout")
    val cs = clients(tenant)
    var added = 0; var unmapped = Set.empty[String]
    for (tan, name, section, date, paid, tds) <- rows do
      val known = q("SELECT client_id FROM practice_tds_credits WHERE tenant_id=? AND deductor_tan=? AND client_id IS NOT NULL LIMIT 1", tenant, tan)(_.getString(1)).headOption
      val client = known.orElse(clientFor(cs, name).map(_.id))
      if client.isEmpty then unmapped += s"$name ($tan)"
      added += exec("""INSERT INTO practice_tds_credits(tenant_id, deductor_tan, deductor_name, client_id, section, quarter, transaction_date, amount_paid_paise, tds_paise, file_name)
                       VALUES (?,?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING""", tenant, tan, name, client.orNull, section, quarterOf(date), date, paid, tds, fileName)
    Audit.log(tenant, by, "practice.26as_imported", fileName, ujson.Obj("rows" -> rows.size, "added" -> added, "unmapped" -> unmapped.size))
    ujson.Obj("rows" -> rows.size, "added" -> added, "unmappedDeductors" -> ujson.Arr.from(unmapped.toList.sorted.map(ujson.Str(_))))

  def mapDeductor(tenant: String, tan: String, clientId: String, by: String): Int =
    val n = exec("UPDATE practice_tds_credits SET client_id=? WHERE tenant_id=? AND deductor_tan=?", clientId, tenant, tan)
    Audit.log(tenant, by, "practice.deductor_mapped", tan, ujson.Obj("client_id" -> clientId))
    n

  /** TDS in the books (what clients withheld from our bills) against Form 26AS, per client and quarter. */
  def tdsReconciliation(tenant: String): List[ujson.Obj] =
    val books = q("""SELECT a.bill_id, b.client_id, r.value_date, a.tds_paise FROM practice_allocations a JOIN practice_bills b USING (bill_id)
                     LEFT JOIN practice_receipts r USING (receipt_id) WHERE a.tenant_id=? AND a.tds_paise > 0""", tenant)(r =>
      (r.getString(2), quarterOf(Option(r.getObject(3, classOf[LocalDate])).getOrElse(LocalDate.now())), r.getLong(4)))
    val credits = q("SELECT coalesce(client_id, 'unmapped:' || deductor_tan), quarter, sum(tds_paise) FROM practice_tds_credits WHERE tenant_id=? GROUP BY 1,2", tenant)(r =>
      (r.getString(1), r.getString(2)) -> r.getLong(3)).toMap
    val bookTotals = books.groupMapReduce(x => (x._1, x._2))(_._3)(_ + _)
    val names = clients(tenant).map(c => c.id -> c.name).toMap
    (bookTotals.keySet ++ credits.keySet).toList.sortBy(k => (k._2, k._1)).map { k =>
      val inBooks = bookTotals.getOrElse(k, 0L); val in26 = credits.getOrElse(k, 0L)
      ujson.Obj("clientId" -> k._1, "client" -> names.getOrElse(k._1, k._1), "quarter" -> k._2, "booksPaise" -> inBooks, "form26asPaise" -> in26,
        "shortfallPaise" -> math.max(0L, inBooks - in26), "status" -> (if in26 >= inBooks then "matched" else if in26 == 0 then "missing" else "short"))
    }

  // ---------- today ----------
  def today(tenant: String, now: LocalDate = LocalDate.now()): ujson.Obj =
    val open = bills(tenant, Some("open"))
    val overdue = open.filter(_.daysLate(now) > 0)
    val monthStart = now.withDayOfMonth(1)
    val received = q("SELECT coalesce(sum(cash_paise),0), coalesce(sum(tds_paise),0) FROM practice_allocations WHERE tenant_id=? AND at >= ?", tenant, monthStart)(r => (r.getLong(1), r.getLong(2))).head
    val toCheck = receipts(tenant, Some("needs_review")).size
    val shortfall = tdsReconciliation(tenant).map(_("shortfallPaise").num.toLong).sum
    ujson.Obj("owedPaise" -> open.map(_.outstanding).sum, "openBills" -> open.size, "overduePaise" -> overdue.map(_.outstanding).sum, "overdueBills" -> overdue.size,
      "receivedThisMonthPaise" -> received._1, "tdsThisMonthPaise" -> received._2, "receiptsToCheck" -> toCheck, "tdsShortfallPaise" -> shortfall,
      "oldest" -> ujson.Arr.from(overdue.sortBy(b => -b.daysLate(now)).take(5).map(b => ujson.Obj("billId" -> b.id, "client" -> b.clientName,
        "daysLate" -> b.daysLate(now), "outstandingPaise" -> b.outstanding))))
