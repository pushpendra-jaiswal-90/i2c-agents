package i2c.agents

import java.nio.file.{Files, Path}
import java.util.UUID
import i2c.api.RouteQuery

/** AP payments agent: propose a run, wait for a named approver, release it, build the bank file,
  * send payment advices, then apply the bank's status (pain.002) or statement debits. */
object Payables:
  val agentId = "ap-payments"
  private def newRun() = s"ap-${UUID.randomUUID().toString.take(8)}"

  def propose(tenant: String, asOf: String, execDate: String): Unit =
    val mcp = Mcp(agentId, newRun(), tenant)
    val blocked = routeCheck(mcp, tenant, asOf)
    val r = mcp.call("erp-ap", "propose_payment_run", ujson.Obj("tenant_id" -> tenant, "as_of" -> asOf, "execution_date" -> execDate,
      "blocked_vendors" -> ujson.Arr.from(blocked.map((v, why) => ujson.Obj("vendor_id" -> v, "reason" -> why)))))
    for run <- r("runs").arr do
      println(s"${run("run_id").str}: ${run("payments").arr.size} payment(s), ${Explain.money(run("total_cents").num.toLong, run("currency").str)} (draft, needs approval)")
      for p <- run("payments").arr do
        println(f"  ${p("payment_id").str}%-28s ${p("vendor_name").str.take(28)}%-28s ${p("rail").str}%-6s ${Explain.money(p("amount_cents").num.toLong, run("currency").str)}%16s" +
          (if p("tds_cents").num > 0 then s"  TDS ${Explain.money(p("tds_cents").num.toLong, run("currency").str)}" else ""))
    for x <- r("excluded").arr do println(s"  left out ${x("bill_id").str} (${x("vendor_id").str}): ${x("reason").str}")

  /** Before a run: every vendor with a bill due is checked with route_options (sanctions regimes for both countries and
    * the currency, screening of the vendor and its bank, an open rail). Prohibited vendors are never paid; vendors that
    * need a review or a license wait until compliance records a clearance (`route clear`). */
  def routeCheck(mcp: Mcp, tenant: String, asOf: String): List[(String, String)] =
    PaymentRequests.migrate()
    val home = Db.use(db => Db.rows(db, "SELECT country FROM tenants WHERE tenant_id=?", tenant)(_.getString(1))).head
    val due = Db.use(db => Db.rows(db,
      """SELECT v.vendor_id, v.name, v.country, v.bank_id, b.currency, sum(b.open_cents) FROM bills b JOIN vendors v USING (vendor_id)
         WHERE b.tenant_id=? AND b.open_cents > 0 AND b.due_date <= ?::date GROUP BY 1,2,3,4,5 ORDER BY 1""", tenant, asOf)(r =>
      (r.getString(1), r.getString(2), r.getString(3), Option(r.getString(4)), r.getString(5), r.getLong(6))))
    due.flatMap { (vid, name, country, bankId, ccy, amount) =>
      val q = RouteQuery(home, country, ccy, amount.max(1L), "pay", Some(name), bankId.filter(_ => country != "IN"))
      val ans = PaymentRequests.routeAnswer(mcp.call("payments", "route_options", PaymentRequests.routeQueryJson(q)))
      val cleared = PaymentRequests.clearance(tenant, s"vendor:$vid")
      ans.verdict match
        case "available" => None
        case "prohibited" =>
          Audit.log(tenant, s"agent:$agentId", "route.blocked", s"vendor:$vid", ujson.Obj("verdict" -> ans.verdict, "summary" -> ans.summary, "currency" -> ccy, "country" -> country))
          Some(vid -> s"route prohibited: ${ans.summary}")
        case v if cleared.isDefined => None
        case v =>
          Audit.log(tenant, s"agent:$agentId", "route.held", s"vendor:$vid", ujson.Obj("verdict" -> v, "summary" -> ans.summary, "currency" -> ccy, "country" -> country))
          Some(vid -> s"compliance review needed before paying (${ans.summary}) - clear it on the Routes page or with: i2c -t $tenant route-clear --vendor $vid --by NAME --note 'what was checked'")
    }

  /** A named approver signs off the exact run total. */
  def approve(runId: String, approver: String): Unit = Db.use { db =>
    val (status, ccy, total) = Db.rows(db, "SELECT status, currency_mix, total_cents FROM payment_runs WHERE run_id=?", runId)(r => (r.getString(1), r.getString(2), r.getLong(3)))
      .headOption.getOrElse(sys.error(s"no run $runId"))
    if status != "draft" then sys.error(s"$runId is $status, not draft")
    Db.exec(db, "INSERT INTO approvals(token, subject, currency, amount_cents, approver) VALUES (?,?,?,?,?)", s"apv-${UUID.randomUUID()}", runId, ccy, total, approver)
    println(s"$runId (${Explain.money(total, ccy)}) approved by $approver")
  }

  def release(tenant: String, execDate: String): Unit =
    val runs = Db.use(db => Db.rows(db,
      "SELECT r.run_id, r.currency_mix, r.total_cents, a.token FROM payment_runs r JOIN approvals a ON a.subject = r.run_id WHERE r.tenant_id=? AND r.status='draft' ORDER BY r.run_id", tenant)(
      r => (r.getString(1), r.getString(2), r.getLong(3), r.getString(4))))
    if runs.isEmpty then { println("no approved draft runs"); return }
    val mcp = Mcp(agentId, newRun(), tenant)
    for (runId, ccy, total, token) <- runs do
      val rel = mcp.call("erp-ap", "release_payment_run", ujson.Obj("tenant_id" -> tenant, "run_id" -> runId, "currency" -> ccy,
        "total_cents" -> total, "execution_date" -> execDate, "approval_token" -> token))
      val args = ujson.Obj("tenant_id" -> tenant, "format" -> rel("format"), "batch" -> rel("batch"), "channel" -> rel("channel"))
      if rel("layout") != ujson.Null then args("layout") = rel("layout")
      val file = mcp.call("payments", "build_payment_file", args)
      mcp.call("erp-ap", "record_payment_file", ujson.Obj("tenant_id" -> tenant, "run_id" -> runId, "file_name" -> file("file_name")))
      println(s"$runId released: ${file("file_name").str} (${file("payments").num.toInt} payments) -> ${file("path").str}")
      advices(mcp, tenant, rel("batch")("payments").arr.map(_("end_to_end_id").str).toList)

  /** One payment advice as HTML, with the tenant's template, or with `draft` when previewing an edit. */
  def adviceHtml(tenant: String, paymentId: String, draft: Option[String] = None): String =
    val mcp = Mcp(agentId, newRun(), tenant)
    val tpl = draft.orElse(mcp.call("erp-ap", "get_document_template", ujson.Obj("tenant_id" -> tenant, "doc_type" -> "payment_advice"))("template").strOpt)
    val data = mcp.call("erp-ap", "get_payment_advice", ujson.Obj("tenant_id" -> tenant, "payment_id" -> paymentId))
    val args = ujson.Obj("doc_type" -> "payment_advice", "data" -> data)
    tpl.foreach(t => args("template") = t)
    mcp.call("documents", "render_document", args)("html").str

  private def advices(mcp: Mcp, tenant: String, paymentIds: List[String]): Unit =
    val tpl = mcp.call("erp-ap", "get_document_template", ujson.Obj("tenant_id" -> tenant, "doc_type" -> "payment_advice"))("template").strOpt
    val out = Path.of(Config.dataDir, "outbox", tenant, "advices")
    Files.createDirectories(out)
    for pid <- paymentIds do
      val data = mcp.call("erp-ap", "get_payment_advice", ujson.Obj("tenant_id" -> tenant, "payment_id" -> pid))
      val args = ujson.Obj("doc_type" -> "payment_advice", "data" -> data)
      tpl.foreach(t => args("template") = t)
      Files.writeString(out.resolve(s"$pid.html"), mcp.call("documents", "render_document", args)("html").str)
    println(s"  ${paymentIds.size} payment advice(s) -> $out")

  /** Apply a pain.002 status report the bank returned. */
  def status(tenant: String, file: String): Unit =
    val mcp = Mcp(agentId, newRun(), tenant)
    val st = mcp.call("payments", "parse_payment_status", ujson.Obj("content" -> Files.readString(Path.of(file))))
    val r = mcp.call("erp-ap", "apply_payment_status", ujson.Obj("tenant_id" -> tenant, "original_message_id" -> st("original_message_id"), "payments" -> st("payments")))
    println(s"${r("run_id").str}: ${r("run_status").str}")
    for (p, s) <- r("payments").arr.zip(st("payments").arr) do
      println(f"  ${p("payment_id").str}%-28s ${s("status").str}%-5s -> ${p("outcome").str}" + s.obj.get("reason_text").flatMap(_.strOpt).map(t => s"  ($t)").getOrElse(""))

  /** Confirm payments from statement debits, for banks that send no pain.002. */
  def debits(tenant: String): Unit =
    val mcp = Mcp(agentId, newRun(), tenant)
    val bank = mcp.call("bank-remittance", "get_bank_items", ujson.Obj("tenant_id" -> tenant, "direction" -> "DBIT"))
    val debits = ujson.Arr.from(bank("items").arr.map(t => ujson.Obj("bank_ref" -> t("bank_ref"), "end_to_end_id" -> t.obj.getOrElse("end_to_end_id", ujson.Null),
      "utr" -> t.obj.getOrElse("utr", ujson.Null), "amount_cents" -> t("amount_cents"), "currency" -> t("currency"))))
    val r = mcp.call("erp-ap", "apply_bank_debits", ujson.Obj("tenant_id" -> tenant, "debits" -> debits))
    for d <- r("debits").arr do println(s"  ${d("bank_ref").strOpt.getOrElse("-")}: ${d("outcome").str}${d("payment_id").strOpt.map(p => s" ($p)").getOrElse("")}")

/** Stands in for the bank in the demo: reads a pain.001 from the outbox and writes the pain.002 a bank would return.
  * Every payment settles with a UTR, except creditors whose name is listed in BANK_SIM_REJECT (account closed, AC04). */
object BankSim:
  def respond(tenant: String): Unit =
    val out = Path.of(Config.dataDir, "outbox", tenant)
    val reject = sys.env.getOrElse("BANK_SIM_REJECT", "FastMove").split(",").map(_.trim).filter(_.nonEmpty)
    val files = Option(out.toFile.listFiles()).getOrElse(Array.empty[java.io.File]).filter(_.getName.endsWith(".xml")).sortBy(_.getName)
    val dir = Path.of(Config.dataDir, "bank-responses", tenant)
    Files.createDirectories(dir)
    for f <- files do
      val x = scala.xml.XML.loadFile(f)
      val msgId = (x \\ "GrpHdr" \ "MsgId").text
      val txs = (x \\ "CdtTrfTxInf").zipWithIndex.map { (t, i) =>
        val e2e = (t \ "PmtId" \ "EndToEndId").text
        val name = (t \ "Cdtr" \ "Nm").text
        if reject.exists(name.contains) then
          s"<TxInfAndSts><OrgnlEndToEndId>$e2e</OrgnlEndToEndId><TxSts>RJCT</TxSts><StsRsnInf><Rsn><Cd>AC04</Cd></Rsn><AddtlInf>Closed account number</AddtlInf></StsRsnInf></TxInfAndSts>"
        else
          s"<TxInfAndSts><OrgnlEndToEndId>$e2e</OrgnlEndToEndId><TxSts>ACSC</TxSts><AcctSvcrRef>HDFCN52026121800${f"${i + 1}%06d"}</AcctSvcrRef></TxInfAndSts>"
      }
      val grp = if txs.exists(_.contains("RJCT")) then "PART" else "ACSC"
      val xml = s"""<?xml version="1.0" encoding="UTF-8"?>
<Document xmlns="urn:iso:std:iso:20022:tech:xsd:pain.002.001.10"><CstmrPmtStsRpt><GrpHdr><MsgId>STS-$msgId</MsgId><CreDtTm>2026-12-18T18:00:00</CreDtTm></GrpHdr>
<OrgnlGrpInfAndSts><OrgnlMsgId>$msgId</OrgnlMsgId><OrgnlMsgNmId>pain.001.001.09</OrgnlMsgNmId><GrpSts>$grp</GrpSts></OrgnlGrpInfAndSts>
<OrgnlPmtInfAndSts>${txs.mkString("\n")}</OrgnlPmtInfAndSts></CstmrPmtStsRpt></Document>
"""
      val target = dir.resolve(s"pain002-$msgId.xml")
      Files.writeString(target, xml)
      println(s"bank simulator: $target")
