package i2c.agents

/** A deployment is one subscribing firm. Companies managed by the firm share its purchases. */
object Subscriptions:
  val products = Set("ar","ap")
  def active(): Set[String] = Db.use { db =>
    Db.rows(db,"""SELECT DISTINCT product FROM module_payments
      WHERE revoked_at IS NULL AND starts_at<=now() AND ends_at>now()""")(_.getString(1)).toSet
  }
