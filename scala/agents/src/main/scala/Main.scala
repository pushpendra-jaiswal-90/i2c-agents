package i2c.agents

/** One jar, one command line:
  *   seed | seed reset
  *   cash run --tenant T | cash approve --case ID --approver NAME | cash resume --tenant T
  *   invoice render --tenant T [--invoice ID]
  *   template put --tenant T --doc-type invoice|credit_note|debit_note|payment_advice --file F --author NAME
  *   ap propose --tenant T [--as-of D] [--exec-date D] | ap approve --run ID --approver NAME | ap release --tenant T [--exec-date D]
  *   ap status --tenant T --file F | ap debits --tenant T
  *   bank-sim --tenant T
  *   evaluate
  */
object Main:
  private val usage = """usage: java -jar agents.jar <command>
  seed                           demo tenants; does nothing if the database already has tenants
  seed reset                     wipes ALL data (every tenant) and seeds the demo tenants again
  cash run --tenant T            cash approve --case ID --approver NAME            cash resume --tenant T
  cash confirm --case ID --by NAME         confirm a suggested match (auto mode off)
  intake settings --tenant T [--auto on|off] [--threshold 0.90] [--watch on|off] --by NAME
  intake channels --tenant T               intake simulate --tenant T --channel C [--invoice ID] [--amount 1234.50]
  audit --tenant T [--limit 50]
  invoice render --tenant T [--invoice ID]
  template put --tenant T --doc-type invoice|credit_note|debit_note|payment_advice --file F --author NAME
  ap propose --tenant T [--as-of 2026-12-18] [--exec-date 2026-12-18]
  ap approve --run ID --approver NAME      ap release --tenant T [--exec-date D]
  ap status --tenant T --file pain002.xml  ap debits --tenant T
  bank-sim --tenant T
  synth [--tenant synth-in] [--customers 2000] [--months 24] [--receipts 1500] [--vendors 200] [--seed 42] [--as-of D]
  risk score --tenant T [--as-of D]      risk orders --tenant T      risk check --tenant T --customer C --amount 250000.00
  evaluate [--gold gold.json] [--ap no]  evaluate-risk --tenant T"""

  def main(args: Array[String]): Unit =
    // print rupee signs and Indian names correctly whatever the terminal locale says
    System.setOut(java.io.PrintStream(java.io.FileOutputStream(java.io.FileDescriptor.out), true, java.nio.charset.StandardCharsets.UTF_8))
    val (pos, flags) = parse(args.toList)
    def need(k: String) = flags.getOrElse(k, fail(s"missing --$k"))
    def asOf = flags.get("as-of").map(java.time.LocalDate.parse).getOrElse(java.time.LocalDate.now())
    try
      pos match
        case List("seed") => Seed.main()
        case List("seed", "reset") => Seed.main(reset = true)
        case List("synth") =>
          val d = Synth.Opts()
          Synth.run(Synth.Opts(flags.getOrElse("tenant", d.tenant), flags.get("customers").map(_.toInt).getOrElse(d.customers),
            flags.get("months").map(_.toInt).getOrElse(d.months), flags.get("seed").map(_.toLong).getOrElse(d.seed),
            flags.get("as-of").map(java.time.LocalDate.parse).getOrElse(d.asOf), flags.get("receipts").map(_.toInt).getOrElse(d.receipts),
            flags.get("vendors").map(_.toInt).getOrElse(d.vendors)))
        case List("risk", "score") => Risk.score(need("tenant"), asOf)
        case List("risk", "orders") => Risk.decideOrders(need("tenant"), asOf)
        case List("risk", "check") => println(ujson.write(Risk.whatIf(need("tenant"), need("customer"), (BigDecimal(need("amount")) * 100).toLongExact, asOf), indent = 2))
        case List("evaluate-risk") => if !Synth.evaluateRisk(need("tenant")) then sys.exit(1)
        case List("cash", "run") => CashApp.run(need("tenant"))
        case List("cash", "approve") => CashApp.approve(need("case"), need("approver"))
        case List("cash", "resume") => CashApp.resume(need("tenant"))
        case List("cash", "confirm") => CashApp.confirm(need("case"), need("by"))
        case List("intake", "settings") =>
          def onOff(k: String) = flags.get(k).map { case "on" | "true" | "yes" => true; case "off" | "false" | "no" => false; case v => fail(s"--$k on|off, not $v") }
          val t = need("tenant")
          val st = if Seq("auto", "threshold", "watch").exists(flags.contains) then
            Settings.set(t, onOff("auto"), flags.get("threshold").map(_.toDouble), onOff("watch"), need("by"))
          else Settings.get(t)
          println(f"$t: auto mode ${if st.autoPost then "on" else "off"}, confidence threshold ${st.minConfidence}%.2f, watch inbox ${if st.watchInbox then "on" else "off"}" +
            st.updatedBy.map(b => s" (last changed by $b, ${st.updatedAt})").getOrElse(""))
        case List("intake", "channels") =>
          Schema.migrate(); Intake.ensureDemoChannels()
          val t = need("tenant")
          Db.use(db => Db.rows(db, "SELECT channel_id, kind, coalesce(profile,'auto'), signature, enabled FROM intake_channels WHERE tenant_id=? ORDER BY channel_id", t)(r =>
            f"  ${r.getString(1)}%-14s ${r.getString(2)}%-9s profile ${r.getString(3)}%-12s signature ${r.getString(4)}%-9s ${if r.getBoolean(5) then "enabled" else "disabled"}  POST /api/intake/$t/${r.getString(1)}"))
            .foreach(println)
        case List("intake", "simulate") =>
          Intake.simulate(need("tenant"), need("channel"), flags.get("invoice"), flags.get("amount").map(a => (BigDecimal(a) * 100).toLongExact),
            sys.env.getOrElse("I2C_API_URL", "http://localhost:8090"))
        case List("audit") =>
          Schema.migrate()
          Db.use(db => Db.rows(db, s"SELECT to_char(at, 'YYYY-MM-DD HH24:MI:SS'), actor, action, coalesce(subject,''), details::text, coalesce(before::text,''), coalesce(after::text,'') FROM audit_log WHERE tenant_id=? ORDER BY id DESC LIMIT ${flags.get("limit").flatMap(_.toIntOption).getOrElse(50)}", need("tenant"))(r =>
            s"${r.getString(1)}  ${r.getString(2)}  ${r.getString(3)}  ${r.getString(4)}  ${r.getString(5).take(160)}" + (if r.getString(6).nonEmpty then s"  before ${r.getString(6)} after ${r.getString(7)}" else "")))
            .reverse.foreach(println)
        case List("invoice", "render") => Invoicing.render(need("tenant"), flags.get("invoice"))
        case List("template", "put") => Invoicing.putTemplate(need("tenant"), need("doc-type"), need("file"), need("author"))
        case List("ap", "propose") => Payables.propose(need("tenant"), flags.getOrElse("as-of", "2026-12-18"), flags.getOrElse("exec-date", "2026-12-18"))
        case List("ap", "approve") => Payables.approve(need("run"), need("approver"))
        case List("ap", "release") => Payables.release(need("tenant"), flags.getOrElse("exec-date", "2026-12-18"))
        case List("ap", "status") => Payables.status(need("tenant"), need("file"))
        case List("ap", "debits") => Payables.debits(need("tenant"))
        case List("bank-sim") => BankSim.respond(need("tenant"))
        case List("evaluate") => Evaluate.main(flags.getOrElse("gold", "gold.json"), flags.get("ap").forall(_ != "no"))
        case _ => fail(usage)
    catch
      case e: ToolError =>
        System.err.println(s"refused: ${e.code}: ${e.message}"); sys.exit(2)
    sys.exit(0) // the stateless MCP clients hold no session; exit without waiting on pooled HTTP threads

  private def fail(msg: String): Nothing = { System.err.println(msg); sys.exit(64) }

  private def parse(args: List[String]): (List[String], Map[String, String]) = args match
    case Nil => (Nil, Map.empty)
    case k :: v :: rest if k.startsWith("--") =>
      val (p, f) = parse(rest); (p, f + (k.drop(2) -> v))
    case k :: Nil if k.startsWith("--") => fail(s"$k needs a value")
    case x :: rest =>
      val (p, f) = parse(rest); (x :: p, f)
