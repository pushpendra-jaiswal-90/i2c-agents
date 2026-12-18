package i2c.agents

import java.time.LocalDate
import java.util.UUID

/** Credit-risk agent: scores every customer for churn and payment risk, and decides pending orders.
  *   features (erp-ar, SQL) -> scorecards (Rust scoring) -> risk_scores snapshot; pending orders -> assess_order -> set_order_status
  * The scores and decisions are deterministic; a person can override any hold from the console. */
object Risk:
  val agentId = "credit-risk"
  private def newRun() = s"risk-${UUID.randomUUID().toString.take(8)}"

  def features(mcp: Mcp, tenant: String, asOf: LocalDate, customer: Option[String] = None): Vector[ujson.Value] =
    val args = ujson.Obj("tenant_id" -> tenant, "as_of" -> asOf.toString)
    customer.foreach(c => args("customer_id") = c)
    mcp.call("erp-ar", "get_customer_features", args)("customers").arr.toVector

  def score(tenant: String, asOf: LocalDate): Unit =
    val runId = newRun()
    val mcp = Mcp(agentId, runId, tenant)
    val feats = features(mcp, tenant, asOf)
    val results = feats.grouped(500).flatMap(b => mcp.call("scoring", "score_customers", ujson.Obj("customers" -> ujson.Arr.from(b)))("results").arr).toVector
    val byId = feats.map(f => f("customer_id").str -> f).toMap
    Db.use { db =>
      db.setAutoCommit(false)
      Db.exec(db, "DELETE FROM risk_scores WHERE tenant_id=?", tenant)
      val ps = db.prepareStatement("""INSERT INTO risk_scores(tenant_id, customer_id, as_of, currency, revenue_12m_cents, exposure_cents, churn_score, churn_band,
                                      credit_score, credit_band, result, run_id) VALUES (?,?,?,?,?,?,?,?,?,?,?::jsonb,?)""")
      for h <- results do
        val f = byId(h("customer_id").str)
        ps.setString(1, tenant); ps.setString(2, h("customer_id").str); ps.setObject(3, asOf); ps.setString(4, f("currency").str)
        ps.setLong(5, h("revenue_12m_cents").num.toLong); ps.setLong(6, h("exposure_cents").num.toLong)
        ps.setDouble(7, h("churn_score").num); ps.setString(8, h("churn_band").str); ps.setDouble(9, h("credit_score").num); ps.setString(10, h("credit_band").str)
        ps.setString(11, ujson.write(ujson.Obj("churn_signals" -> h("churn_signals"), "credit_signals" -> h("credit_signals"), "actions" -> h("actions"), "features" -> f)))
        ps.setString(12, runId)
        ps.addBatch()
      ps.executeBatch()
      db.commit()
    }
    def count(k: String, b: String) = results.count(_(k).str == b)
    val ccy = feats.headOption.map(_("currency").str).getOrElse("INR")
    val atRisk = results.filter(_("churn_band").str == "high").map(_("revenue_12m_cents").num.toLong).sum
    println(s"$runId [$tenant]: scored ${results.size} customers as of $asOf")
    println(s"  churn  high ${count("churn_band", "high")}, medium ${count("churn_band", "medium")}, low ${count("churn_band", "low")}; " +
      s"12-month revenue of high-churn customers ${Explain.money(atRisk, ccy)}")
    println(s"  credit high ${count("credit_band", "high")}, medium ${count("credit_band", "medium")}, low ${count("credit_band", "low")}")

  private val statusFor = Map("approve" -> "approved", "approve_with_conditions" -> "approved_with_conditions", "hold" -> "held", "prepay" -> "prepay_requested")

  /** Decide every order waiting for credit. */
  def decideOrders(tenant: String, asOf: LocalDate): Unit =
    val runId = newRun()
    val mcp = Mcp(agentId, runId, tenant)
    val orders = mcp.call("erp-ar", "list_pending_orders", ujson.Obj("tenant_id" -> tenant))("orders").arr
    if orders.isEmpty then { println("no orders waiting for credit"); return }
    val feats = features(mcp, tenant, asOf).map(f => f("customer_id").str -> f).toMap
    val counts = scala.collection.mutable.TreeMap.empty[String, Int]
    for o <- orders do
      val d = assess(mcp, feats(o("customer_id").str), o("amount_cents").num.toLong, alreadyPending = true)
      val st = statusFor(d("decision").str)
      mcp.call("erp-ar", "set_order_status", ujson.Obj("tenant_id" -> tenant, "order_id" -> o("order_id"), "status" -> st, "decided_by" -> runId, "decision" -> d))
      counts(st) = counts.getOrElse(st, 0) + 1
    println(s"$runId [$tenant]: ${orders.size} order(s) decided: " + counts.map((k, v) => s"$k $v").mkString(", "))

  /** The decision for an order of `amount` (pending orders in the features exclude it unless `alreadyPending`). */
  def assess(mcp: Mcp, f: ujson.Value, amount: Long, alreadyPending: Boolean): ujson.Value =
    val feats = ujson.copy(f)
    if alreadyPending then feats("pending_orders_cents") = (feats("pending_orders_cents").num.toLong - amount).max(0L)
    mcp.call("scoring", "assess_order", ujson.Obj("customer" -> feats, "order_cents" -> amount))

  /** What-if for the console: no order is created. */
  def whatIf(tenant: String, customer: String, amount: Long, asOf: LocalDate): ujson.Value =
    val mcp = Mcp(agentId, newRun(), tenant)
    val f = features(mcp, tenant, asOf, Some(customer)).headOption.getOrElse(throw ToolError("customer_not_found", s"$customer is not a customer of $tenant"))
    assess(mcp, f, amount, alreadyPending = false)

  /** A person overrides the agent: release a held order, or confirm the hold with a prepayment request. */
  def override_(tenant: String, orderId: String, status: String, person: String): Unit =
    val mcp = Mcp(agentId, newRun(), tenant)
    mcp.call("erp-ar", "set_order_status", ujson.Obj("tenant_id" -> tenant, "order_id" -> orderId, "status" -> status, "decided_by" -> person))
    println(s"$orderId -> $status by $person")
