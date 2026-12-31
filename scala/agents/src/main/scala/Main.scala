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
  evaluate [--gold gold.json] [--ap no]  evaluate-risk --tenant T
  deductions run --tenant T              credit propose --tenant T          quality check --tenant T [--days 7]
  forecast --tenant T [--currency C] [--weeks 13] [--as-of D]
  remittance read --tenant T --file F    read a remittance PDF or email; values not found in it go to field review
  journal --tenant T [--as-of D] [--dry-run no]      SAP FI journal of the day's postings
  webhooks deliver                       practice evaluate                  policy show --tenant T
  audit verify --tenant T                migrate"""

  def main(args: Array[String]): Unit =
    // print rupee signs and Indian names correctly whatever the terminal locale says
    System.setOut(java.io.PrintStream(java.io.FileOutputStream(java.io.FileDescriptor.out), true, java.nio.charset.StandardCharsets.UTF_8))
    val (pos, flags) = parse(args.toList)
    def need(k: String) = flags.getOrElse(k, fail(s"missing --$k"))
    def asOf = flags.get("as-of").map(java.time.LocalDate.parse).getOrElse(java.time.LocalDate.now())
    try
      val products = pos match
        case ("ap"|"bank-sim") :: _ => Set("ap")
        case "template" :: _ if flags.get("doc-type").contains("payment_advice") => Set("ap")
        case ("cash"|"invoice"|"intake"|"risk"|"template"|"forecast"|"credit"|"deductions"|"quality"|
              "remittance"|"replies"|"journal"|"message"|"connectors") :: _ => Set("ar")
        case _ => Set.empty[String]
      if products.nonEmpty then
        Platform.migrate()
        val missing=products -- Subscriptions.active()
        if missing.nonEmpty then fail(s"Active subscription required for ${missing.mkString(", ")}")
      pos match
        case List("seed") => Seed.main(); TargetSeed.run(reset = false)
        case List("seed", "reset") => Seed.main(reset = true); TargetSeed.run(reset = true)
        case List("deductions", "run") => Deductions.run(need("tenant"))
        case List("credit", "propose") => Credit.propose(need("tenant"))
        case List("forecast") => Forecast.run(need("tenant"), flags.get("currency"), flags.get("weeks").map(_.toInt).getOrElse(13), asOf)
        case List("quality", "check") => println(s"${InvoiceQuality.checkRecent(need("tenant"), flags.get("days").map(_.toInt).getOrElse(7))} invoice(s) checked")
        case List("remittance", "read") =>
          val f = java.nio.file.Path.of(need("file"))
          val r = Extraction.ingest(need("tenant"), f.getFileName.toString, java.nio.file.Files.readAllBytes(f), flags.getOrElse("by", "cli"))
          println(s"${r.id}: ${r.status} by ${r.method}, ${r.tasks} field(s) to check, customer ${r.customer.getOrElse("unknown")}")
        case List("journal") => println(Integrations.journal(need("tenant"), asOf, flags.get("dry-run").forall(_ != "no"), flags.getOrElse("by", "cli")).render(indent = 2))
        case List("webhooks", "deliver") => val (d, f) = Integrations.deliver(); println(s"$d delivered, $f failed")
        case List("practice", "evaluate") => if !TargetSeed.evaluate() then sys.exit(1)
        case List("policy", "show") => println(Policy.get(need("tenant")).render(indent = 2))
        case List("audit", "verify") =>
          Platform.migrate()
          Db.use(db => Db.rows(db, "SELECT checked, broken_at FROM audit_verify(?)", need("tenant"))(r => (r.getLong(1), Option(r.getObject(2))))).foreach { (n, b) =>
            println(s"$n chained audit row(s) checked: ${b.map(x => s"BROKEN at row $x").getOrElse("intact")}"); if b.isDefined then sys.exit(1) }
        case List("migrate") => Platform.migrate(); Platform.applied().foreach((id, at) => println(s"$id  $at"))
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
        case List("cash", "investigate") => println(Reasoner.investigate(need("case"), "agent:exception-reasoner").render(indent = 2))
        case List("cash", "adopt") => println(Reasoner.adopt(need("case"), need("by")))
        case List("connectors", "put") =>
          val c = Connectors.put(need("tenant"), need("id"), need("kind"), flags.getOrElse("mode", "sandbox"),
            flags.get("config").map(j => ujson.Obj.from(ujson.read(j).obj)).getOrElse(ujson.Obj()), need("by"))
          println(c.json.render())
        case List("connectors", "run") => println(Connectors.run(need("tenant"), need("id"), flags.getOrElse("by", "system:cli")))
        case List("connectors", "list") => Connectors.list(need("tenant")).foreach(c => println(f"${c.id}%-16s ${c.kind}%-14s ${c.mode}%-8s ${if c.enabled then "on" else "OFF"}%-4s ${c.lastResult.getOrElse("")}"))
        // bookkeeping (Tally, MCSCA): `connectors run` syncs and reconciles; these show and send vouchers
        case List("books", "status") =>
          val d = Books.dashboard(need("tenant"), Subscriptions.active())
          for b <- d("books").arr do
            println(s"${b("connector")("id").str} (${b("connector")("kind").str}, ${b("connector")("mode").str})")
            for (side, s) <- b("summary").obj if s != ujson.Null do
              println(f"  $side%-3s i2c ${Books.rupees(s("i2cOpen").num.toLong)}%15s  books ${Books.rupees(s("booksBalance").num.toLong)}%15s  difference ${Books.rupees(s("difference").num.toLong)}%12s  ${s("mismatches").num.toInt} to review")
            println(s"  vouchers ready ${b("exports")("ready").num.toInt}, blocked ${b("exports")("blocked").num.toInt}")
        case List("books", "export") =>
          val c = Connectors.get(need("tenant"), need("id"))
          if !Books.kinds(c.kind) then fail(s"${c.id} is not a bookkeeping connector")
          val r = Books.send(c, flags.getOrElse("by", "system:cli"), dryRun = flags.get("dry-run").contains("true"))
          println(ujson.Obj("ready" -> r("ready"), "blocked" -> r("blocked"), "sent" -> r("sent"), "failed" -> r("failed"), "file" -> r.obj.getOrElse("file", ujson.Null)).render())
        case List("message", "send") =>
          println(Connectors.Messaging.send(need("tenant"), need("channel"), flags.get("customer"), need("to"), need("text"), flags.get("template"), flags.getOrElse("by", "system:cli")).render())
        case List("secrets", "put") =>
          val v = Option(System.console()).map(c => new String(c.readPassword(s"value for ${need("name")}: "))).getOrElse(scala.io.StdIn.readLine())
          Secrets.put(flags.getOrElse("tenant", "*"), need("name"), v, need("by")); println("stored")
        case List("secrets", "list") => Secrets.list(flags.getOrElse("tenant", "*")).foreach(i => println(f"${i.name}%-32s ${i.keyVersion}%-4s ${i.createdBy}%-20s ${i.createdAt}  read ${i.lastReadAt.getOrElse("never")}"))
        case List("secrets", "rotate") => println(s"${Secrets.rotate(need("by"))} secret(s) re-sealed under ${Secrets.keys.head._1}")
        case List("rls", "check") =>
          val missing = Rls.uncovered()
          println(if missing.isEmpty then "row-level security: every tenant table has a policy" else s"tables without a policy: ${missing.mkString(", ")}")
        case List("replies", "read") =>
          val f = java.nio.file.Paths.get(need("file"))
          println(Replies.ingest(need("tenant"), need("from"), "", java.nio.file.Files.readString(f), "agent:reply-reader").render(indent = 2))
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
        case List("shadow-evaluate") =>
          Platform.migrate()
          val t=need("tenant")
          val labels=ujson.read(java.nio.file.Files.readString(java.nio.file.Path.of(Config.dataDir).resolve(need("gold"))))("cases").arr.toList
          EvalGate.shadow(t,labels.filter(_("tenant").str==t),flags.getOrElse("source","bank"))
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
