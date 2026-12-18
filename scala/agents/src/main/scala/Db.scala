package i2c.agents

import java.sql.{Connection, DriverManager, PreparedStatement, ResultSet}
import scala.util.Using

object Db:
  def conn(): Connection = DriverManager.getConnection(Config.databaseUrl, Config.dbUser, Config.dbPassword)
  def use[T](f: Connection => T): T = Using.resource(conn())(f)

  def ps(c: Connection, sql: String, params: Any*): PreparedStatement =
    val p = c.prepareStatement(sql)
    params.zipWithIndex.foreach { (v, i) =>
      v match
        case null | None => p.setObject(i + 1, null)
        case Some(x)     => p.setObject(i + 1, x)
        case l: Long     => p.setLong(i + 1, l)
        case n: Int      => p.setInt(i + 1, n)
        case d: Double   => p.setDouble(i + 1, d)
        case b: Boolean  => p.setBoolean(i + 1, b)
        case d: java.time.LocalDate => p.setObject(i + 1, d)
        case a: Array[Int] => p.setArray(i + 1, c.createArrayOf("integer", a.map(Int.box)))
        case other       => p.setString(i + 1, other.toString)
    }
    p

  def exec(c: Connection, sql: String, params: Any*): Int = Using.resource(ps(c, sql, params*))(_.executeUpdate())
  def rows[T](c: Connection, sql: String, params: Any*)(f: ResultSet => T): List[T] =
    Using.resource(ps(c, sql, params*)) { p =>
      val rs = p.executeQuery()
      Iterator.continually(rs).takeWhile(_.next()).map(f).toList
    }
