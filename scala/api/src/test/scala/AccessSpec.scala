package i2c.server

class AccessSpec extends munit.FunSuite:
  import Access.*
  val key = "K" * 40
  val roles = List("operator","approver","treasury","viewer","manager")
  val users = roles.map(r => Member(r, r, Set("firm-a")))
  val owner = configure(Map("I2C_KEY" -> key)).authenticate(Some("Bearer " + key))

  test("individual can onboard all clients and handle every step alone"):
    owner.createCompany()
    for company <- List("a","b") do owner.requireCompany(company)
    for action <- List(List("runs","propose"), List("runs","r","approve"), List("runs","release"), List("cases","id","approve"), List("cash","resume"), List("intake","channels","id","secret")) do
      owner.check("POST", action)

  test("enterprise keys scope reads and preserve separation of duties"):
    val json = s"""[{"name":"Mira","role":"operator","companies":["firm-a"],"key":"$key"}]"""
    val directory = configure(Map("I2C_USERS" -> json))
    val operator = directory.authenticate(Some("Bearer " + key))
    assertEquals(operator.name, "Mira")
    assertEquals(intercept[Api.HttpError](operator.requireCompany("firm-b")).status,404)
    for h <- List(None, Some(key), Some("Bearer wrong")) do
      assertEquals(intercept[Api.HttpError](directory.authenticate(h)).status,401)
    for m <- users do
      m.check("GET",List("runs"))
      intercept[Api.HttpError](m.createCompany())
      for (role, path) <- List("operator" -> "runs/propose","approver" -> "runs/id/approve",
          "treasury" -> "runs/release","manager" -> "import","operator" -> "cases/id/confirm",
          "approver" -> "orders/id/override","treasury" -> "cash/resume") do
        def check() = m.check("POST", path.split("/").toList)
        if role == m.role then check() else assertEquals(intercept[Api.HttpError](check()).status,403)
      intercept[Api.HttpError](m.check("POST",List("unknown")))

  test("no fallback to individual privileges on configuration errors"):
    intercept[IllegalArgumentException](configure(Map.empty))
    intercept[IllegalArgumentException](configure(Map("I2C_USERS" -> "[]", "I2C_KEY" -> key)))
    intercept[IllegalArgumentException](new Directory(users.map(key -> _)))
    intercept[IllegalArgumentException](new Directory(List(key -> owner, "Z"*40 -> owner)))
    intercept[IllegalArgumentException](configure(Map("I2C_USERS" -> s"""[{"name":"Mira","role":"individual","companies":["*"],"key":"$key"}]""")))

  test("marketplace separates listing, selection and provider administration"):
    val paths = List("operator" -> "market","operator" -> "market/id/invite",
      "operator" -> "market/id/withdraw","approver" -> "market/id/select/offer",
      "manager" -> "market/services","manager" -> "market/services/id/remove",
      "operator" -> "market/services/id/save")
    for (role,path) <- paths do
      val parts = path.split("/").toList
      owner.check("POST",parts)
      for user <- users do
        if user.role == role then user.check("POST",parts)
        else intercept[Api.HttpError](user.check("POST",parts))

  test("only individual and operator keys can change contacts and send reminders"):
    for op <- List("contact","prepare","confirm","email","revoke") do
      val path = List("collections",op)
      owner.check("POST",path)
      for user <- users do
        if user.role=="operator" then user.check("POST",path)
        else intercept[Api.HttpError](user.check("POST",path))

  test("payment requests, settlement and route clearance follow separation of duties"):
    for m <- users do
      m.check("POST", List("routes"))
      for (role, path) <- List("operator" -> "requests", "operator" -> "requests/id/cancel", "approver" -> "requests/id/clear",
          "approver" -> "routes/clear", "treasury" -> "settle") do
        def check() = m.check("POST", path.split("/").toList)
        if role == m.role then check() else assertEquals(intercept[Api.HttpError](check()).status, 403)
    owner.check("POST", List("settle"))
