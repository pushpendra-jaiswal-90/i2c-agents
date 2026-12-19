package i2c.agents


/** Plain-language explanation for each case. The LLM explains; it never decides or moves money.
  * With no Anthropic credentials the explanation comes from a template, so the pipeline runs offline. */
object Explain:
  private val system =
    "You explain cash-application decisions to accounts-receivable analysts. Given a payment and the deterministic matcher's result, " +
      "write two or three plain sentences: what the payment covered, any deductions, TDS, bank charges or problems, and what happens next. " +
      "Use only facts in the JSON. Amounts are in minor units of the currency (paise for INR, cents for USD); write them in major units."

  def money(minor: Long, ccy: String): String =
    val sign = if minor < 0 then "-" else ""
    val whole = (minor.abs / 100).toString
    // Indian grouping for rupees (12,34,56,789), Western for everything else
    val grouped =
      if ccy == "INR" && whole.length > 3 then whole.dropRight(3).reverse.grouped(2).map(_.reverse).toList.reverse.mkString(",") + "," + whole.takeRight(3)
      else whole.reverse.grouped(3).map(_.reverse).toList.reverse.mkString(",")
    val s = f"$grouped.${minor.abs % 100}%02d"
    sign + (if ccy == "INR" then s"₹$s" else if ccy == "USD" then s"$$$s" else s"$ccy $s")

  def template(c: ujson.Value): String =
    val m = c("match")
    val ccy = c("currency").str
    val apps = m.obj.get("applications").map(_.arr.toList).getOrElse(Nil)
    val parts = List.newBuilder[String]
    parts += s"Payment ${c("payment_ref").str} of ${money(c("amount_cents").num.toLong, ccy)}${c.obj.get("rail").flatMap(_.strOpt).map(r => s" by $r").getOrElse("")} " +
      s"from ${c.obj.get("customer_id").flatMap(_.strOpt).getOrElse("an unknown payer")} is ${m("exception_type").str.replace('_', ' ')} (confidence ${f"${m("confidence").num}%.2f"})."
    if apps.nonEmpty then
      val ded = m.obj.get("deduction_total_cents").map(_.num.toLong).getOrElse(0L)
      val chg = apps.map(a => a.obj.get("bank_charges_cents").map(_.num.toLong).getOrElse(0L)).sum
      parts += s"It applies to ${apps.size} invoice(s)" +
        (if ded > 0 then s" with ${money(ded, ccy)} withheld or deducted" else "") +
        (if chg > 0 then s" and ${money(chg, ccy)} of bank charges" else "") + "."
    m.obj.get("notes").foreach(_.arr.foreach(n => parts += n.str))
    parts += (c("status").str match
      case "posted" => "Posted automatically."
      case "needs_review" => "Routed to an analyst."
      case "awaiting_approval" => "Waiting for a named approver because of the amount."
      case other => other)
    parts.result().filter(_.nonEmpty).mkString(" ")

  /** The explanation goes through the model gateway (task "explanation"): routed, redacted, metered, with the
    * template as the fallback. */
  def explain(c: ujson.Value, tenant: String = ""): String =
    if tenant.isEmpty then return template(c)
    val facts = ujson.Obj.from(Seq("payment_ref", "customer_id", "currency", "amount_cents", "rail", "status", "match").flatMap(k => c.obj.get(k).map(k -> _)))
    try ModelGateway.complete(tenant, "explanation", system, facts.render(), template(c)).text
    catch case e: Exception => template(c)
