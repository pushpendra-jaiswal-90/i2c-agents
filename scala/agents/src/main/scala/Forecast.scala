package i2c.agents

import java.time.LocalDate
import java.util.UUID

/** Cash forecast: a read-only layer over the ledger. It writes only its own results (forecasts table) and no other
  * module depends on it. The arithmetic runs in Rust (scoring/forecast_receipts); this object gathers the inputs,
  * backtests the method on six earlier dates and turns the backtest error into the likely range. */
object Forecast:
  val agentId = "forecasting"

  private def q[T](sql: String, ps: Any*)(f: java.sql.ResultSet => T): List[T] = Db.use(db => Db.rows(db, sql, ps*)(f))

  /** Product line of an invoice: the HSN chapter of its first line, else the customer's segment. */
  private val productLine = """coalesce(nullif(left((SELECT l.hsn FROM invoice_lines l WHERE l.invoice_id = i.invoice_id ORDER BY l.line_no LIMIT 1), 4), ''), c.segment, 'general')"""

  def inputs(tenant: String, ccy: String, asOf: LocalDate, weeks: Int): ujson.Obj =
    Platform.migrate()
    val history = q(s"""SELECT customer_id, pl, due_date::text, paid_at::text, disputed, short_share FROM (
        SELECT i.customer_id, $productLine AS pl, i.due_date, i.paid_at,
          EXISTS (SELECT 1 FROM deductions d WHERE d.invoice_id = i.invoice_id AND d.status IN ('disputed','recovered')) AS disputed,
          coalesce((SELECT sum(d.amount_cents) FROM deductions d WHERE d.invoice_id = i.invoice_id), 0)::float8 / i.amount_cents AS short_share,
          row_number() OVER (PARTITION BY i.customer_id ORDER BY i.paid_at DESC) AS rn
        FROM invoices i JOIN customers c USING (customer_id)
        WHERE i.tenant_id=? AND i.currency=? AND i.paid_at IS NOT NULL AND i.paid_at <= ? AND i.paid_at > ?::date - 540) x WHERE rn <= 60""",
      tenant, ccy, asOf, asOf)(r => ujson.Obj("customer_id" -> r.getString(1), "product_line" -> r.getString(2), "due_date" -> r.getString(3),
        "paid_date" -> r.getString(4), "disputed" -> r.getBoolean(5), "short_share" -> r.getDouble(6)))
    // open as of the date: raised by then and not paid by then (for a backtest date, today's open balance is not known,
    // so the whole amount counts)
    val today = asOf == LocalDate.now()
    val open = q(s"""SELECT i.invoice_id, i.customer_id, $productLine, i.due_date::text, ${if today then "i.open_cents" else "i.amount_cents"},
          EXISTS (SELECT 1 FROM deductions d WHERE d.invoice_id = i.invoice_id AND d.status = 'disputed')
            OR EXISTS (SELECT 1 FROM ar_reminders a WHERE a.invoice_id = i.invoice_id AND a.reply = 'dispute'),
          (SELECT max(a.promised)::text FROM ar_reminders a WHERE a.invoice_id = i.invoice_id AND a.reply = 'promise' AND a.promised >= ?),
          coalesce((SELECT r.credit_score FROM risk_scores r WHERE r.tenant_id = i.tenant_id AND r.customer_id = i.customer_id), 0.05)
        FROM invoices i JOIN customers c USING (customer_id)
        WHERE i.tenant_id=? AND i.currency=? AND i.invoice_date <= ? AND ${if today then "i.open_cents > 0" else "(i.paid_at IS NULL OR i.paid_at > ?)"}""",
      (List[Any](asOf, tenant, ccy, asOf) ++ (if today then Nil else List(asOf)))*)(r =>
      ujson.Obj("invoice_id" -> r.getString(1), "customer_id" -> r.getString(2), "product_line" -> r.getString(3), "due_date" -> r.getString(4),
        "open_cents" -> r.getLong(5), "disputed" -> r.getBoolean(6), "promise_date" -> Option(r.getString(7)).map(ujson.Str(_)).getOrElse(ujson.Null),
        "default_probability" -> r.getDouble(8)))
    val runRates = q(s"""SELECT $productLine AS pl, sum(i.amount_cents) / 12, coalesce(percentile_disc(0.5) WITHIN GROUP (ORDER BY i.due_date - i.invoice_date), 30)
        FROM invoices i JOIN customers c USING (customer_id) WHERE i.tenant_id=? AND i.currency=? AND i.invoice_date > ?::date - 84 AND i.invoice_date <= ? GROUP BY 1""",
      tenant, ccy, asOf, asOf)(r => ujson.Obj("product_line" -> r.getString(1), "weekly_cents" -> r.getLong(2), "terms_days" -> r.getInt(3)))
    val keep = q("""SELECT i.customer_id, avg(CASE WHEN i.paid_at IS NOT NULL AND i.paid_at <= a.promised + 2 THEN 1.0 ELSE 0.0 END)
        FROM ar_reminders a JOIN invoices i USING (invoice_id) WHERE a.tenant_id=? AND a.reply='promise' AND a.promised < ? GROUP BY 1""", tenant, asOf)(r =>
      ujson.Obj("customer_id" -> r.getString(1), "keep_rate" -> r.getDouble(2)))
    ujson.Obj("as_of" -> asOf.toString, "weeks" -> weeks, "history" -> ujson.Arr.from(history), "open" -> ujson.Arr.from(open),
      "run_rates" -> ujson.Arr.from(runRates), "promise_stats" -> ujson.Arr.from(keep))

  /** Actual receipts per week after a date: invoices paid in that week (by amount). */
  private def actuals(tenant: String, ccy: String, from: LocalDate, weeks: Int): List[Long] =
    val byWeek = q("""SELECT ((paid_at - ?::date) / 7)::int, sum(amount_cents) FROM invoices WHERE tenant_id=? AND currency=? AND paid_at > ? AND paid_at <= ?::date + ? GROUP BY 1""",
      from, tenant, ccy, from, from, weeks * 7)(r => r.getInt(1) -> r.getLong(2)).toMap
    (0 until weeks).map(w => byWeek.getOrElse(w, 0L)).toList

  def run(tenant: String, ccy: Option[String] = None, weeks: Int = 13, asOf: LocalDate = LocalDate.now()): ujson.Obj =
    val currency = ccy.getOrElse(q("SELECT base_currency FROM tenants WHERE tenant_id=?", tenant)(_.getString(1)).head)
    val mcp = Mcp(agentId, s"fc-${UUID.randomUUID().toString.take(8)}", tenant)
    val now = mcp.call("scoring", "forecast_receipts", inputs(tenant, currency, asOf, weeks))
    // backtest: six earlier forecasts, four weeks apart, each compared with what actually arrived. Only dates with a
    // full horizon of actuals behind them count.
    val lastPaid = q("SELECT max(paid_at) FROM invoices WHERE tenant_id=? AND currency=?", tenant, currency)(r => Option(r.getObject(1, classOf[LocalDate]))).head
    val tests = lastPaid.toList.flatMap { lp =>
      (1 to 6).map(k => lp.minusWeeks(weeks.toLong + 4L * (k - 1))).filter(_.isBefore(asOf)).map { d =>
        val f = mcp.call("scoring", "forecast_receipts", inputs(tenant, currency, d, weeks))
        val predicted = f("weeks").arr.map(_("expected_cents").num.toLong).toList
        val actual = actuals(tenant, currency, d, weeks)
        val absErr = predicted.zip(actual).map((p, a) => math.abs(p - a)).sum
        val total = actual.sum
        ujson.Obj("as_of" -> d.toString, "predicted_cents" -> predicted.sum, "actual_cents" -> total, "weeks" -> predicted.size,
          "weekly_abs_error_cents" -> absErr, "total_error_pct" -> (if total > 0 then ((predicted.sum - total).toDouble / total * 1000).round / 10.0 else 0.0))
      }
    }
    val weeksCompared = tests.map(_("weeks").num.toInt).sum
    val actualSum = tests.map(_("actual_cents").num).sum
    val weeklyError = if actualSum > 0 then tests.map(_("weekly_abs_error_cents").num).sum / actualSum else 0.0
    val bias = if actualSum > 0 then (tests.map(_("predicted_cents").num).sum - actualSum) / actualSum else 0.0
    val worst = tests.map(t => math.abs(t("total_error_pct").num) / 100).maxOption.getOrElse(0.15)
    val total = now("total_expected_cents").num.toLong
    val result = ujson.Obj("currency" -> currency, "forecast" -> now,
      "range" -> ujson.Obj("low_cents" -> math.min(now("total_low_cents").num.toLong, (total * (1 - worst)).toLong),
        "high_cents" -> math.max(now("total_high_cents").num.toLong, (total * (1 + worst)).toLong)),
      "backtest" -> ujson.Obj("forecasts" -> tests.size, "weeks_compared" -> weeksCompared, "weekly_error_pct" -> (weeklyError * 1000).round / 10.0,
        "bias_pct" -> (bias * 1000).round / 10.0, "runs" -> ujson.Arr.from(tests),
        "note" -> "disputes, promises and the default allowance use current records and are not backtested"))
    val id = s"FC-${UUID.randomUUID().toString.take(8)}"
    Db.use(db => Db.exec(db, "INSERT INTO forecasts(id, tenant_id, as_of, currency, result) VALUES (?,?,?,?,?::jsonb)", id, tenant, asOf, currency, result.render()))
    Audit.log(tenant, s"agent:$agentId", "forecast.run", id, ujson.Obj("currency" -> currency, "total_cents" -> total, "backtests" -> tests.size))
    println(s"forecast [$tenant] $currency: ${Explain.money(total, currency)} over $weeks weeks; backtest ${tests.size} runs, weekly error ${(weeklyError * 1000).round / 10.0}%")
    result ++ ujson.Obj("id" -> id)

  extension (o: ujson.Obj) private def ++(other: ujson.Obj): ujson.Obj = ujson.Obj.from(o.value ++ other.value)

  def latest(tenant: String): Option[ujson.Value] =
    Platform.migrate()
    q("SELECT id, as_of::text, result::text, to_char(created_at,'YYYY-MM-DD HH24:MI') FROM forecasts WHERE tenant_id=? ORDER BY created_at DESC LIMIT 1", tenant)(r =>
      ujson.read(r.getString(3)).obj ++ ujson.Obj("id" -> r.getString(1), "asOf" -> r.getString(2), "createdAt" -> r.getString(4))).headOption
