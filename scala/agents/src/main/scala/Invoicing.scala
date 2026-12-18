package i2c.agents

import java.nio.file.{Files, Path}
import java.util.UUID

/** Renders each tenant's invoices with that tenant's own template (or the default), and the GST e-invoice JSON
  * for B2B invoices. Arithmetic happens in Rust before the template sees a number. */
object Invoicing:
  def render(tenant: String, only: Option[String]): Unit =
    val runId = s"inv-${UUID.randomUUID().toString.take(8)}"
    val mcp = Mcp("invoicing", runId, tenant)
    val tpl = mcp.call("erp-ar", "get_document_template", ujson.Obj("tenant_id" -> tenant, "doc_type" -> "invoice"))
    val template = tpl("template").strOpt
    val ids = only.map(List(_)).getOrElse(mcp.call("erp-ar", "list_invoices", ujson.Obj("tenant_id" -> tenant))("invoice_ids").arr.map(_.str).toList)
    val out = Path.of(Config.dataDir, "outbox", tenant, "invoices")
    Files.createDirectories(out)
    println(s"$runId [$tenant]: ${ids.size} invoice(s), ${template.map(_ => s"tenant template v${tpl("version").num.toInt}").getOrElse("default template")}")
    for id <- ids do
      val doc = mcp.call("erp-ar", "get_invoice_document", ujson.Obj("tenant_id" -> tenant, "invoice_id" -> id))
      val computed = mcp.call("documents", "compute_invoice", ujson.Obj("invoice" -> doc("invoice")))
      val args = ujson.Obj("doc_type" -> "invoice", "data" -> doc)
      template.foreach(t => args("template") = t)
      val html = mcp.call("documents", "render_document", args)("html").str
      Files.writeString(out.resolve(s"$id.html"), html)
      computed.obj.get("e_invoice").filter(_ != ujson.Null).foreach(e => Files.writeString(out.resolve(s"$id.einvoice.json"), ujson.write(e, indent = 2)))
      println(f"  $id%-14s ${computed("tax_regime").str}%-12s ${Explain.money(computed("total_cents").num.toLong, doc("invoice")("currency").str)}%18s  -> ${out.resolve(s"$id.html")}" +
        (if computed.obj.get("e_invoice").exists(_ != ujson.Null) then " (+ e-invoice JSON)" else ""))

  /** One invoice as HTML, with the tenant's active template, or with `draft` when previewing an edit. */
  def renderHtml(tenant: String, invoiceId: String, draft: Option[String] = None): String =
    val mcp = Mcp("invoicing", s"inv-${UUID.randomUUID().toString.take(8)}", tenant)
    val template = draft.orElse(mcp.call("erp-ar", "get_document_template", ujson.Obj("tenant_id" -> tenant, "doc_type" -> "invoice"))("template").strOpt)
    val doc = mcp.call("erp-ar", "get_invoice_document", ujson.Obj("tenant_id" -> tenant, "invoice_id" -> invoiceId))
    val args = ujson.Obj("doc_type" -> "invoice", "data" -> doc)
    template.foreach(t => args("template") = t)
    mcp.call("documents", "render_document", args)("html").str

  /** Check a draft template against the built-in sample document. Right(sample size) or Left(error). */
  def check(tenant: String, docType: String, body: String): Either[String, Int] =
    val mcp = Mcp("template-admin", s"tpl-${UUID.randomUUID().toString.take(8)}", tenant)
    val r = mcp.call("documents", "check_template", ujson.Obj("doc_type" -> docType, "template" -> body))
    if r("valid").bool then Right(r("sample_bytes").num.toInt) else Left(r("error").str)

  /** Check a template, then store it as the tenant's new active version. Right(version) or Left(why it was rejected). */
  def saveTemplate(tenant: String, docType: String, body: String, author: String): Either[String, Int] =
    check(tenant, docType, body).map { _ =>
      val mcp = Mcp("template-admin", s"tpl-${UUID.randomUUID().toString.take(8)}", tenant)
      val server = if docType == "payment_advice" then "erp-ap" else "erp-ar"
      mcp.call(server, "put_document_template", ujson.Obj("tenant_id" -> tenant, "doc_type" -> docType, "body" -> body, "checked" -> true, "author" -> author))("version").num.toInt
    }

  def putTemplate(tenant: String, docType: String, file: String, author: String): Unit =
    saveTemplate(tenant, docType, Files.readString(Path.of(file)), author) match
      case Right(v) => println(s"$tenant $docType template v$v is active")
      case Left(e) => println(s"template rejected: $e"); sys.exit(1)
