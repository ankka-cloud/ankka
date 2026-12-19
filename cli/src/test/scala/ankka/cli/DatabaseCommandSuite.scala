package ankka.cli

import com.sun.net.httpserver.HttpServer
import munit.FunSuite

import java.io.{ByteArrayOutputStream, PrintStream}
import java.net.{InetAddress, InetSocketAddress}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

/**
 * The commands of managed databases (feature 071): what each asks the control plane and what it
 * prints, against a stand-in that answers whatever the case sets.
 */
final class DatabaseCommandSuite extends FunSuite:

  private var server: HttpServer       = null
  private var config: Path             = null
  private var previous: Option[String] = None
  @volatile private var answer: String = "{}"
  @volatile private var asked: String  = ""
  @volatile private var body: String   = ""

  override def beforeAll(): Unit =
    config = Files.createTempFile("ankka-cli-database", ".json")
    Files.writeString(config, "{}")
    previous = sys.props.get("ankka.config")
    sys.props.put("ankka.config", config.toString): Unit
    server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress, 0), 0)
    server.createContext(
      "/",
      exchange =>
        asked = s"${exchange.getRequestMethod} ${exchange.getRequestURI}"
        body = String(exchange.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
        val bytes = answer.getBytes(StandardCharsets.UTF_8)
        exchange.getResponseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(200, bytes.length.toLong)
        exchange.getResponseBody.write(bytes)
        exchange.close()
    )
    server.start()

  override def afterAll(): Unit =
    if server != null then server.stop(0)
    Files.deleteIfExists(config): Unit
    previous match
      case Some(p) => sys.props.put("ankka.config", p): Unit
      case None    => sys.props.remove("ankka.config"): Unit

  private def run(args: String*): String =
    val out  = ByteArrayOutputStream()
    val err  = ByteArrayOutputStream()
    val url  = s"http://127.0.0.1:${server.getAddress.getPort}"
    val code =
      Main.run(args ++ Vector("--url", url, "--token", "t"), PrintStream(out), PrintStream(err))
    assertEquals(code, 0, err.toString(StandardCharsets.UTF_8))
    out.toString(StandardCharsets.UTF_8).trim

  test("a project asks for a host of its own and its class, and is told where it is") {
    answer =
      """{"replicas":1,"host":"own","hostClass":"large","backend":"managed","hostInUse":"own"}"""
    val out =
      run(
        "projects",
        "database",
        "set",
        "bank",
        "--host",
        "own",
        "--class",
        "large",
        "--replicas",
        "1"
      )
    assertEquals(asked, "PUT /projects/bank/database")
    assertEquals(body, """{"replicas":1,"host":"own","hostClass":"large"}""")
    for line <- Vector("backend      managed", "host         own", "class        large") do
      assert(out.contains(line), out)
    run("projects", "database", "get", "bank"): Unit
    assertEquals(asked, "GET /projects/bank/database")
  }

  test("a project in the cluster is printed as it was") {
    answer = """{"replicas":0}"""
    val out = run("projects", "database", "get", "shop")
    assert(!out.contains("backend") && !out.contains("host"), out)
  }

  test("a service's database credential is issued again") {
    answer = """{"project":"shop","service":"cart","generation":2}"""
    val out = run("services", "database", "reissue", "cart", "-p", "shop")
    assertEquals(asked, "POST /projects/shop/services/cart/database/credential")
    assert(out.contains("'cart'") && out.contains("rotation grace"), out)
  }

  test("the installation says where project databases are made") {
    answer =
      """{"platformVersion":"1","database":{"backend":"managed","ownHosts":true,"sharedClass":"large"}}"""
    assert(run("installation").contains("database   managed, shared class large"))
    answer =
      """{"platformVersion":"1","database":{"backend":"managed","ownHosts":false,"sharedClass":""}}"""
    assert(run("installation").contains("shared class the smallest, no hosts of a project's own"))
    answer = """{"platformVersion":"1","database":{"backend":"cluster","ownHosts":true}}"""
    assert(run("installation").linesIterator.exists(_.trim == "database   cluster"))
  }

  private val restored =
    """{"name":"ankka-db-r1","moment":"2026-12-19T12:00:00Z","phase":"Verified","projects":[
      |{"project":"shop","phase":"Verified","services":[{"name":"cart","present":true,"journalRows":12,"highestSequence":4}]},
      |{"project":"games","phase":"Failed","detail":"it could not be read"}],
      |"switches":[{"from":"ankka-db","to":"ankka-db-r1","by":"root"}]}""".stripMargin.replace(
      "\n",
      ""
    )

  test("a platform administrator restores the shared host and reads what each project holds") {
    answer = restored
    run("installation", "database", "restore", "--to", "2026-12-19T12:00:00Z"): Unit
    assertEquals(asked, "POST /installation/database/restores")
    assertEquals(body, """{"targetTime":"2026-12-19T12:00:00Z"}""")
    val out = run("installation", "database", "restores", "ankka-db-r1")
    assertEquals(asked, "GET /installation/database/restores/ankka-db-r1")
    assert(out.linesIterator.exists(l => l.contains("shop") && l.contains("12")), out)
    assert(out.contains("games: Failed: it could not be read"), out)
    assert(out.contains("switched from ankka-db to ankka-db-r1 by root"), out)
    answer = s"[$restored]"
    assert(run("installation", "database", "restores").contains("ankka-db-r1"))
    assertEquals(asked, "GET /installation/database/restores")
  }

  test(
    "every project on the shared host is switched together, and back, and what was not is said"
  ) {
    answer =
      """{"to":"ankka-db-r1","switched":["shop"],"notSwitched":[{"project":"late","why":"made after"}]}"""
    val out = run("installation", "database", "switch", "--to", "ankka-db-r1")
    assertEquals(asked -> body, "POST /installation/database/switch" -> """{"to":"ankka-db-r1"}""")
    assertEquals(out, "switched to ankka-db-r1: shop\nnot switched: late: made after")
    answer = """{"to":"shared","switched":["shop"]}"""
    assertEquals(
      run("installation", "database", "switch", "--back"),
      "switched to the host they left: shop"
    )
    assertEquals(body, """{"to":"shared"}""")
  }

  test("a managed project's status says which host it is on and what the cloud made") {
    answer =
      """{"id":"bank","backedUp":true,"target":"none","database":{"cluster":"ankka-db","instances":2,"readyInstances":2,"backend":"managed","host":"own","replicasAsked":3}}"""
    val out = run("projects", "status", "bank")
    assert(out.contains("(managed, a database host of its own): 2/2 ready"), out)
    assert(out.contains("3 replicas asked for and 1 made, as the cloud provider says"), out)
    answer =
      answer.replace(""""replicasAsked":3""", """"replicasAsked":1""").replace("own", "shared")
    val shared = run("projects", "status", "bank")
    assert(shared.contains("(managed, the shared database host)"), shared)
    assert(!shared.contains("asked for"), shared)
  }
