package gateway

/** What the control plane decides for one tool call. */
enum Decision:
  case Allow
  case Block(code: String, message: String)

/** A tool that writes. Calls above the currency's threshold (or every call, when alwaysApprove) need an approval token. */
final case class WriteTool(amountArg: String, currencyArg: Option[String], alwaysApprove: Boolean)

/** Policy loaded from policy.json. Pure: no IO, so it is unit-testable. */
final case class Policy(
    thresholds: Map[String, Long],             // currency -> minor units; "default" for the rest
    allow: Map[String, Set[String]],           // agent -> {"server/tool"}
    writeTools: Map[String, WriteTool]         // "server/tool" -> how to read its amount
):
  def threshold(currency: String): Long = thresholds.getOrElse(currency, thresholds.getOrElse("default", 0L))

  /** @param tenant the X-Tenant-Id the agent runs for; a tool call naming another tenant is blocked.
    * @param approvalOk checks an approval token against a currency and amount (backed by the approvals table). */
  def decide(agent: Option[String], tenant: Option[String], server: String, tool: String, args: ujson.Value,
             approvalOk: (String, String, Long) => Boolean): Decision =
    val key = s"$server/$tool"
    val obj = args.objOpt.getOrElse(collection.mutable.LinkedHashMap.empty[String, ujson.Value])
    val argTenant = obj.get("tenant_id").flatMap(_.strOpt)
    agent match
      case None => Decision.Block("unknown_agent", "X-Agent-Id header is required")
      case Some(a) if !allow.getOrElse(a, Set.empty).contains(key) =>
        Decision.Block("tool_not_permitted", s"agent $a may not call $key")
      case Some(_) if argTenant.isDefined && tenant.isEmpty =>
        Decision.Block("tenant_required", "X-Tenant-Id header is required for tenant data")
      case Some(_) if argTenant.isDefined && argTenant != tenant =>
        Decision.Block("tenant_mismatch", s"run is for tenant ${tenant.get}, call names ${argTenant.get}")
      case Some(_) =>
        writeTools.get(key) match
          case None => Decision.Allow
          case Some(w) =>
            val dryRun = obj.get("dry_run").flatMap(_.boolOpt).getOrElse(false)
            val amount = obj.get(w.amountArg).flatMap(_.numOpt).map(_.toLong).getOrElse(Long.MaxValue)
            val ccy = w.currencyArg.flatMap(obj.get).flatMap(_.strOpt).getOrElse("default")
            val limit = threshold(ccy)
            if !w.alwaysApprove && (dryRun || amount <= limit) then Decision.Allow
            else
              obj.get("approval_token").flatMap(_.strOpt) match
                case Some(t) if approvalOk(t, ccy, amount) => Decision.Allow
                case Some(_) => Decision.Block("approval_invalid", s"approval token does not cover $ccy $amount")
                case None => Decision.Block("approval_required",
                  if w.alwaysApprove then s"$key always needs a named approver ($ccy $amount)"
                  else s"$key for $ccy $amount exceeds the $ccy $limit threshold; a named approver must sign off")

object Policy:
  def fromJson(text: String): Policy =
    val j = ujson.read(text)
    Policy(
      thresholds = j("approval_thresholds").obj.map((k, v) => k -> v.num.toLong).toMap,
      allow = j("agents").obj.map((k, v) => k -> v("allow").arr.map(_.str).toSet).toMap,
      writeTools = j("write_tools").obj.map((k, v) => k -> WriteTool(
        v("amount_argument").str,
        v.obj.get("currency_argument").flatMap(_.strOpt),
        v.obj.get("always_approve").flatMap(_.boolOpt).getOrElse(false))).toMap
    )
