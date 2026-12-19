package i2c.server

import i2c.agents.{Audit, Config, Db, Hashing}
import java.nio.file.{Files, Path, LinkOption}
import java.util.Base64
import Api.HttpError

object Originals:
  private val limit = 5 * 1024 * 1024
  private def missing(): Nothing = throw HttpError(404,"missing","Record or original unavailable.")
  private def invalid(): Nothing = throw HttpError(400,"invalid_file","Choose a PDF, PNG or JPEG up to 5 MiB.")
  private def mime(bytes: Array[Byte]): String =
    if bytes.startsWith("%PDF-".getBytes("US-ASCII")) then "application/pdf"
    else if bytes.startsWith(Array[Byte](-119,80,78,71,13,10,26,10)) then "image/png"
    else if bytes.startsWith(Array[Byte](-1,-40,-1)) then "image/jpeg"
    else "text/plain"

  def handle(user: Access.Member,t: String,k: String,q: Map[String,String],method: String,body: => String): ujson.Value =
    val id = q.getOrElse("id",missing())
    val lookup = k match
      case "practice/bills" => "SELECT 1 FROM practice_bills WHERE tenant_id=? AND bill_id=?"
      case "practice/receipts" => "SELECT 1 FROM practice_receipts WHERE tenant_id=? AND receipt_id=?"
      case "invoices" => "SELECT 1 FROM invoices WHERE tenant_id=? AND invoice_id=?"
      case "bills" => "SELECT 1 FROM bills WHERE tenant_id=? AND bill_id=?"
      case "payments" => "SELECT 1 FROM payments WHERE tenant_id=? AND payment_id=?"
      case "receipts" => "SELECT 1 FROM (SELECT tenant_id,payment_ref FROM cases UNION ALL SELECT tenant_id,payment_ref FROM detected_payments) p WHERE tenant_id=? AND payment_ref=? LIMIT 1"
      case _ => missing()
    val actor = user.name
    def audit(action:String,sha:String) = Audit.log(t,actor,"original."+action,id,ujson.Obj("kind"->k,"sha256"->sha))
    Db.use { db =>
      if Db.rows(db,lookup,t,id)(_.getInt(1)).isEmpty then missing()
      if method == "POST" then
        val name = q.getOrElse("name",invalid())
        val bytes = try Base64.getDecoder.decode(body) catch case _: IllegalArgumentException => invalid()
        val ext = name.split("\\.").last.toLowerCase(java.util.Locale.ROOT)
        if name.length > 180 || name.exists(c => c.isControl || "/\\:".contains(c)) || bytes.length > limit ||
          !Map("pdf"->"application/pdf","png"->"image/png","jpeg"->"image/jpeg","jpg"->"image/jpeg").get(ext).contains(mime(bytes)) then invalid()
        val sha = Hashing.sha256(bytes)
        val inserted = Db.exec(db,"INSERT INTO record_originals(tenant_id,kind,record_id,sha256,filename,content,added_by) VALUES (?,?,?,?,?,?,?) ON CONFLICT DO NOTHING",t,k,id,sha,name,bytes,actor)
        if inserted == 1 then audit("attached",sha)
        ujson.Obj("sha"->sha)
      else
        // A statement can include other payments. Only users with bank intake access can see it.
        val bankAccess = scala.util.Try(user.check("POST",List("bank-files"))).isSuccess
        val bank = if k != "receipts" || !bankAccess then None else
          Db.rows(db,"""SELECT m.file_name,m.sha256 FROM detected_payments d JOIN intake_messages m
            ON m.tenant_id=d.tenant_id AND m.file_name=d.first_file
            WHERE d.tenant_id=? AND d.payment_ref=? AND m.status IN ('accepted','baseline')
            AND m.bytes BETWEEN 1 AND ? ORDER BY m.id LIMIT 1""",t,id,limit)(r=>(r.getString(1),r.getString(2))).headOption
        q.get("sha") match
          case None =>
            val files = Db.rows(db,"SELECT filename,sha256 FROM record_originals WHERE tenant_id=? AND kind=? AND record_id=? ORDER BY added_at DESC",t,k,id)(r=>ujson.Obj("name"->r.getString(1),"sha"->r.getString(2),"source"->"Attached"))
            val source = bank.map((name,sha)=>ujson.Obj("name"->name,"sha"->sha,"source"->"Bank file · may include other transactions"))
            ujson.Obj("files"->ujson.Arr.from(source.toList ++ files),"canAttach"->scala.util.Try(user.check("POST",k.split("/").toList :+ "originals")).isSuccess)
          case Some(sha) =>
            val bytes = bank.filter(_._2==sha) match
              case Some((name,_)) =>
                val root = Path.of(Config.dataDir,"inbox").toAbsolutePath.normalize
                val dir = root.resolve(t).normalize
                val file = dir.resolve(name).normalize
                if dir.getParent != root || file.getParent != dir || Files.isSymbolicLink(dir) || !Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS) then missing()
                scala.util.Using.resource(Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS))(_.readNBytes(limit+1))
              case None =>
                Db.rows(db,"SELECT content FROM record_originals WHERE tenant_id=? AND kind=? AND record_id=? AND sha256=?",t,k,id,sha)(_.getBytes(1)).headOption.getOrElse(missing())
            if bytes.length > limit || Hashing.sha256(bytes)!=sha then throw HttpError(409,"integrity","File changed since intake. Preview and download blocked.")
            audit("opened",sha)
            ujson.Obj("mime"->mime(bytes),"data"->Base64.getEncoder.encodeToString(bytes))
    }
