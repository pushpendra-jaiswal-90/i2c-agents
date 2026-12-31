ThisBuild / scalaVersion := "3.7.3"
ThisBuild / organization := "i2c"
ThisBuild / version := "0.2.0"

val mcpSdk    = "io.modelcontextprotocol.sdk" % "mcp" % "2.2.1"
val jetty     = "org.eclipse.jetty.ee10" % "jetty-ee10-servlet" % "12.1.16"
val postgres  = "org.postgresql" % "postgresql" % "42.7.15"
val slf4j     = "org.slf4j" % "slf4j-simple" % "2.0.17"
val upickle   = "com.lihaoyi" %% "upickle" % "4.4.3"
val anthropic = "com.anthropic" % "anthropic-java" % "3.19.0"
val scalaXml  = "org.scala-lang.modules" %% "scala-xml" % "2.4.0"
val munit     = "org.scalameta" %% "munit" % "1.3.6" % Test
val bcprov    = "org.bouncycastle" % "bcprov-jdk18on" % "1.87"   // scrypt password hashing
val pdfbox    = "org.apache.pdfbox" % "pdfbox" % "3.0.8"          // text of remittance PDFs
val nimbus    = "com.nimbusds" % "nimbus-jose-jwt" % "10.11.1"    // OIDC ID token checks (JWKS, RS256/ES256)
val sshd      = "org.apache.sshd" % "sshd-sftp" % "2.21.0"        // bank SFTP connector
val otelApi   = "io.opentelemetry" % "opentelemetry-api" % "1.60.1" // spans; a no-op unless the OpenTelemetry Java agent is attached
val mariadb   = "org.mariadb.jdbc" % "mariadb-java-client" % "3.5.6"  // MCSCA books (MySQL), read only; LGPL

def fatJar(name: String) = Seq(
  assembly / assemblyJarName := s"$name.jar",
  assembly / assemblyMergeStrategy := {
    case PathList("META-INF", "services", _*) => MergeStrategy.concat
    case PathList("META-INF", _*)             => MergeStrategy.discard
    case "module-info.class"                  => MergeStrategy.discard
    case x if x.endsWith("module-info.class") => MergeStrategy.discard
    case _                                    => MergeStrategy.first
  }
)

// Shared by the MCP servers: DB access, tool helpers, the Jetty host, per-tenant templates
lazy val common = (project in file("common"))
  .settings(name := "common", libraryDependencies ++= Seq(mcpSdk, jetty, postgres, slf4j))

// erp-ar MCP server: receivables, cash posting, invoice data and templates
lazy val erpAr = (project in file("erp-ar")).dependsOn(common)
  .settings(name := "erp-ar", fatJar("erp-ar"))

// erp-ap MCP server: payables, payment runs, bank status, payment advices
lazy val erpAp = (project in file("erp-ap")).dependsOn(common)
  .settings(name := "erp-ap", libraryDependencies += munit, fatJar("erp-ap"))

// MCP gateway: per-agent tool scopes, tenant isolation, approval gates, run trace
lazy val gateway = (project in file("gateway"))
  .settings(name := "gateway", libraryDependencies ++= Seq(upickle, postgres, munit), fatJar("gateway"))

// Agents (cash application, invoicing, AP payments), seed data and evaluation: MCP clients through the gateway
lazy val agents = (project in file("agents"))
  .settings(name := "agents", Compile / unmanagedSourceDirectories += (ThisBuild / baseDirectory).value / "shared/src/main/scala",
    libraryDependencies ++= Seq(mcpSdk, postgres, slf4j, upickle, anthropic, scalaXml, bcprov, pdfbox, sshd, otelApi, mariadb, munit), fatJar("agents"))

// API models in shared/ are compiled into both the JVM API and the Scala.js client: one source of truth for the JSON contract.

// HTTP API for the web UI: reads the ledgers, and runs the agents (through the gateway) when a person clicks
lazy val api = (project in file("api")).dependsOn(agents)
  .settings(name := "api", libraryDependencies ++= Seq(jetty, nimbus, munit), fatJar("api")) // shared/ comes in through agents

// Scala.js client for the Next.js app: typed API calls, shared models, money formatting. Emits an ES module into web/lib/i2c.
lazy val webClient = (project in file("web-client")).enablePlugins(ScalaJSPlugin)
  .settings(
    name := "web-client",
    Compile / unmanagedSourceDirectories += (ThisBuild / baseDirectory).value / "shared/src/main/scala",
    libraryDependencies ++= Seq("com.lihaoyi" %%% "upickle" % "4.4.3", "org.scala-js" %%% "scalajs-dom" % "2.8.1", "org.scalameta" %%% "munit" % "1.3.6" % Test),
    scalaJSLinkerConfig ~= (_.withModuleKind(ModuleKind.ESModule)),
    // tests run on Node: name the output .mjs so any Node version loads it as an ES module
    Test / scalaJSLinkerConfig ~= (_.withOutputPatterns(org.scalajs.linker.interface.OutputPatterns.fromJSFile("%s.mjs"))),
    Compile / fastLinkJS / scalaJSLinkerOutputDirectory := (ThisBuild / baseDirectory).value / "../web/lib/i2c",
    Compile / fullLinkJS / scalaJSLinkerOutputDirectory := (ThisBuild / baseDirectory).value / "../web/lib/i2c")

lazy val root = (project in file(".")).aggregate(common, erpAr, erpAp, gateway, agents, api, webClient).settings(publish / skip := true)
