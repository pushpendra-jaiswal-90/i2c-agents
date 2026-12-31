package i2c.server

import i2c.agents.{Audit, Db, Integrations, Outbox}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, StandardOpenOption}
import java.util.concurrent.{Executors, TimeUnit}
import scala.util.control.NonFatal

/** Work the API does on its own:
  *  - the outbox relay: signed webhook deliveries with retries and dead-letter (every 10 s)
  *  - connector health: a channel whose last three messages were unreadable is switched off and reported (every minute)
  *  - audit anchoring: each tenant's chain head is appended to a file outside the database (hourly), so a rewrite of the
  *    database that recomputes every hash still disagrees with the anchors
  * Each job takes a database advisory lock, so with several API instances only one runs it at a time. */
object Background:
  private val pool = Executors.newScheduledThreadPool(2, r => { val t = Thread(r, "i2c-background"); t.setDaemon(true); t })

  private def once(name: String)(f: => Unit): Unit =
    val c = Db.conn()
    try
      val st = c.prepareStatement("SELECT pg_try_advisory_lock(hashtext(?))"); st.setString(1, "job:" + name)
      val rs = st.executeQuery(); rs.next()
      if rs.getBoolean(1) then
        try f
        finally { val u = c.prepareStatement("SELECT pg_advisory_unlock(hashtext(?))"); u.setString(1, "job:" + name); u.execute() }
    catch case NonFatal(e) => System.err.println(s"background $name: $e")
    finally c.close()

  def connectorHealth(): Int =
    val failing = Db.use(db => Db.rows(db,
      """SELECT c.tenant_id, c.channel_id FROM intake_channels c WHERE c.enabled AND c.kind <> 'upload' AND 3 = (
           SELECT count(*) FROM (SELECT status, coalesce(error,'') AS error FROM intake_messages m
             WHERE m.tenant_id = c.tenant_id AND m.channel_id = c.channel_id ORDER BY id DESC LIMIT 3) last
           WHERE status = 'rejected' AND error NOT ILIKE '%signature%' AND error NOT ILIKE '%expired%' AND error NOT ILIKE '%timestamp%')""")(r => (r.getString(1), r.getString(2))))
    for (t, ch) <- failing do
      Db.use(db => Db.exec(db, "UPDATE intake_channels SET enabled=false WHERE tenant_id=? AND channel_id=?", t, ch))
      Audit.log(t, "system:connector-health", "connector.switched_off", ch, ujson.Obj("reason" -> "three unreadable messages in a row"))
      Outbox.emit(t, "connector.switched_off", ch, ujson.Obj("channel" -> ch))
    failing.size

  def anchor(): Unit =
    val dir = Path.of(i2c.agents.Config.dataDir, "audit-anchors")
    Files.createDirectories(dir)
    val heads = Db.use(db => Db.rows(db,
      "SELECT DISTINCT ON (tenant_id) coalesce(tenant_id,'_platform'), id, row_hash FROM audit_log WHERE row_hash IS NOT NULL ORDER BY tenant_id, id DESC")(r =>
      (r.getString(1), r.getLong(2), r.getString(3))))
    val at = java.time.Instant.now().toString
    for (t, id, h) <- heads do
      Files.writeString(dir.resolve(s"$t.log"), s"$at $id $h\n", UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND)

  def start(): Unit =
    pool.scheduleWithFixedDelay(() => once("webhooks")(Integrations.deliver()), 10, 10, TimeUnit.SECONDS)
    pool.scheduleWithFixedDelay(() => once("connector-health")(connectorHealth()), 60, 60, TimeUnit.SECONDS)
    pool.scheduleWithFixedDelay(() => once("audit-anchor")(anchor()), 30, 3600, TimeUnit.SECONDS)
    // scheduled pulls: bank SFTP and API statements, bureau files (each connector says how often); the books (Tally,
    // MCSCA) serve AP as well, so they also run for an AP-only subscription
    pool.scheduleWithFixedDelay(() => once("connectors")(if Billing.current.modules.nonEmpty then i2c.agents.Connectors.due()
      .filter(c => Billing.current.modules("ar") || i2c.agents.Books.kinds(c.kind)).foreach(c =>
      scala.util.Try(i2c.agents.Db.withTenant(c.tenant)(i2c.agents.Connectors.run(c.tenant, c.id, "system:schedule"))))), 45, 60, TimeUnit.SECONDS)

/** Per-address limit on sign-in attempts (10 failures in 10 minutes), on top of the per-account lockout. */
object LoginLimiter:
  private val window = 10 * 60 * 1000L
  private val max = 10
  private val failures = java.util.concurrent.ConcurrentHashMap[String, List[Long]]()
  def check(addr: String): Unit =
    val now = System.currentTimeMillis()
    val recent = Option(failures.get(addr)).getOrElse(Nil).filter(_ > now - window)
    if recent.size >= max then throw Api.HttpError(429, "too_many_attempts", "Too many sign-in attempts from this address: wait ten minutes")
  def failed(addr: String): Unit =
    val now = System.currentTimeMillis()
    failures.compute(addr, (_, l) => now :: Option(l).getOrElse(Nil).filter(_ > now - window))
