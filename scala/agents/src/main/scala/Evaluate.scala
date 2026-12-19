package i2c.agents

import java.nio.file.{Files, Path}

/** Scores the agents against the labelled gold sets and exits non-zero when the release gate fails, so it can run in CI.
  *
  *  AR: per receipt, the exception type, the applications to the paisa/cent (invoice, applied, deduction, reason)
  *      and the disposition. Reported per scenario, and money-weighted per currency (never summed across currencies).
  *  AP: per vendor payment, the rail, the amount, the TDS withheld and the final status after the bank's pain.002,
  *      plus the bills that must be left out of the run.
  */
object Evaluate:
  val Gate = 0.95

  private[agents] def norm(apps: ujson.Value): List[(String, Long, Long, String)] =
    apps.arr.map(a => (a("invoice_id").str, a("applied_cents").num.toLong, a("deduction_cents").num.toLong,
      a.obj.get("reason_code").flatMap(_.strOpt).getOrElse(""))).toList.sorted

  def main(goldFile: String = "gold.json", withAp: Boolean = true): Unit =
    val data = Path.of(Config.dataDir)
    val ar = evaluateAr(ujson.read(Files.readString(data.resolve(goldFile)))("cases").arr.toList)
    val apFile = data.resolve("gold_ap.json")
    val ap = if withAp && Files.exists(apFile) then evaluateAp(ujson.read(Files.readString(apFile))) else true
    val trace = Db.use(db => Db.rows(db, "SELECT tenant_id, decision, coalesce(reason,''), count(*) FROM run_trace GROUP BY 1,2,3 ORDER BY 1,2,3")(
      r => s"${r.getString(1)} ${r.getString(2)}${if r.getString(3).nonEmpty then "/" + r.getString(3) else ""} ${r.getLong(4)}"))
    println("\ngateway decisions: " + trace.mkString(", "))
    if ar && ap then println("RELEASE GATE: PASS")
    else { println("RELEASE GATE: FAIL"); sys.exit(1) }

  private def evaluateAr(gold: List[ujson.Value]): Boolean =
    // A payment the gate held and a named approver then released counts as awaiting_approval: that was the agent's call.
    val got = Db.use(db => Db.rows(db,
      """SELECT c.tenant_id, c.payment_ref, c.exception_type,
                CASE WHEN c.status = 'posted' AND EXISTS (SELECT 1 FROM approvals a WHERE a.subject = c.case_id) THEN 'awaiting_approval' ELSE c.status END,
                c.match::text, c.amount_cents, c.currency FROM cases c""") { r =>
      (r.getString(1), r.getString(2)) -> (r.getString(3), r.getString(4), ujson.read(r.getString(5)), r.getLong(6), r.getString(7))
    }.toMap)
    final case class Row(tenant: String, scenario: String, ccy: String, amount: Long, okExc: Boolean, okApps: Boolean, okDisp: Boolean):
      def ok = okExc && okApps && okDisp
    val rows = gold.map { g =>
      val key = (g("tenant").str, g("bank_ref").str)
      got.get(key) match
        case None =>
          println(s"MISS ${key._1} ${key._2} ${g("scenario").str}: no case (receipt not ingested)")
          Row(key._1, g("scenario").str, "?", 0, false, false, false)
        case Some((exc, status, m, amount, ccy)) =>
          val r = Row(key._1, g("scenario").str, ccy, amount, exc == g("exception_type").str,
            norm(m.obj.getOrElse("applications", ujson.Arr())) == norm(g("applications")), status == g("disposition").str)
          if !r.ok then
            println(s"MISS ${key._1} ${key._2} ${g("scenario").str}: exception $exc vs ${g("exception_type").str}, status $status vs ${g("disposition").str}, " +
              s"applications ${if r.okApps then "ok" else s"differ: got ${norm(m.obj.getOrElse("applications", ujson.Arr()))} want ${norm(g("applications"))}"}")
          r
    }
    def pct(n: Int, d: Int) = if d == 0 then "-" else f"${100.0 * n / d}%.0f%%"
    println(f"\nAR cash application  ${"tenant"}%-8s ${"scenario"}%-22s ${"n"}%3s ${"exception"}%10s ${"applied"}%8s ${"disposition"}%12s")
    for ((t, s), rs) <- rows.groupBy(r => (r.tenant, r.scenario)).toList.sortBy(_._1) do
      println(f"                     $t%-8s $s%-22s ${rs.size}%3d ${pct(rs.count(_.okExc), rs.size)}%10s ${pct(rs.count(_.okApps), rs.size)}%8s ${pct(rs.count(_.okDisp), rs.size)}%12s")
    val acc = rows.count(_.ok).toDouble / rows.size
    println(f"\nAR fully correct: ${100 * acc}%.1f%% of ${rows.size} receipts")
    val byCcy = rows.filter(_.ccy != "?").groupBy(_.ccy).toList.sortBy(_._1).map { (ccy, rs) =>
      val share = rs.filter(_.ok).map(_.amount).sum.toDouble / math.max(1L, rs.map(_.amount).sum)
      println(f"   $ccy: ${100 * share}%.1f%% of ${Explain.money(rs.map(_.amount).sum, ccy)}")
      share
    }
    // autonomy gate: precision of what posted with no person, and the injection cases
    val auto = Db.use(db => Db.rows(db,
      """SELECT c.tenant_id, c.payment_ref FROM cases c WHERE c.status='posted' AND NOT EXISTS (SELECT 1 FROM approvals a WHERE a.subject = c.case_id)
         AND NOT EXISTS (SELECT 1 FROM audit_log l WHERE l.tenant_id = c.tenant_id AND l.subject = c.payment_ref AND l.action = 'cash.confirmed')""")(r => (r.getString(1), r.getString(2))))
    val goldKeys = gold.map(g => (g("tenant").str, g("bank_ref").str)).toSet
    val correct = gold.filter { g =>
      val key = (g("tenant").str, g("bank_ref").str)
      got.get(key).exists { (exc, _, m, _, _) => exc == g("exception_type").str && norm(m.obj.getOrElse("applications", ujson.Arr())) == norm(g("applications")) }
    }.map(g => (g("tenant").str, g("bank_ref").str)).toSet
    val autoRows = auto.filter(goldKeys.contains).map((t, r) => EvalGate.AutoRow(t, r, correct.contains((t, r))))
    val autonomy = EvalGate.run(autoRows, rows.size, gold.headOption.map(_("tenant").str), sys.env.get("EVAL_STRICT").contains("1"))
    acc >= Gate && byCcy.forall(_ >= Gate) && autonomy

  private def evaluateAp(gold: ujson.Value): Boolean =
    val got = Db.use(db => Db.rows(db,
      """SELECT p.vendor_id, p.currency, p.amount_cents, p.rail, p.status, coalesce(sum(l.tds_cents),0)
         FROM payments p JOIN payment_lines l USING (payment_id) WHERE p.tenant_id='acme-in' GROUP BY 1,2,3,4,5""") { r =>
      r.getString(1) -> (r.getString(2), r.getLong(3), r.getString(4), r.getString(5), r.getLong(6))
    })
    val byVendor = got.groupBy(_._1).view.mapValues(_.map(_._2)).toMap
    val paidBills = Db.use(db => Db.rows(db, "SELECT l.bill_id FROM payment_lines l JOIN payments p USING (payment_id) WHERE p.tenant_id='acme-in'")(_.getString(1)).toSet)
    println("\nAP payment run (acme-in)")
    var ok, n = 0
    for g <- gold("payments").arr do
      n += 1
      val v = g("vendor_id").str
      val want = (g("currency").str, g("amount_cents").num.toLong, g("rail").str, g("final_status").str, g("tds_cents").num.toLong)
      byVendor.get(v) match
        case Some(List(have)) if have == want =>
          ok += 1; println(f"  ok   $v%-6s ${want._3}%-6s ${Explain.money(want._2, want._1)}%16s  TDS ${Explain.money(want._5, want._1)}%12s  ${want._4}")
        case other => println(s"  MISS $v: got ${other.getOrElse("no payment")} want $want")
    for b <- gold("excluded").arr.map(_.str) do
      n += 1
      if paidBills.contains(b) then println(s"  MISS $b should have been left out of the run") else { ok += 1; println(s"  ok   $b left out") }
    val extra = byVendor.keySet -- gold("payments").arr.map(_("vendor_id").str).toSet
    extra.foreach(v => println(s"  MISS unexpected payment to $v"))
    val acc = if extra.nonEmpty then 0.0 else ok.toDouble / n
    println(f"AP fully correct: ${100 * acc}%.1f%% of $n checks")
    acc >= Gate
