package ankka.cli

import com.sun.net.httpserver.HttpServer
import munit.FunSuite

import java.io.{ByteArrayOutputStream, PrintStream}
import java.net.{InetAddress, InetSocketAddress}
import java.nio.file.{Files, Path}
import scala.collection.mutable

/**
 * What the commands for members of named projects, for refusing acting for people and for asking
 * who may read a project send (feature 073), against a stand-in control plane.
 */
final class ActingCommandsSuite extends FunSuite:

  private val seen                     = mutable.ArrayBuffer.empty[String]
  private var server: HttpServer       = null
  private var config: Path             = null
  private var previous: Option[String] = None

  override def beforeAll(): Unit =
    config = Files.createTempFile("ankka-cli-acting", ".json")
    // A configured default, which must never limit a member nor scope an invitation.
    Files.writeString(config, """{"project":"configured"}""")
    previous = sys.props.get("ankka.config")
    sys.props.put("ankka.config", config.toString): Unit
    server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress, 0), 0)
    server.createContext(
      "/",
      exchange =>
        val body = String(exchange.getRequestBody.readAllBytes(), "UTF-8")
        val path = exchange.getRequestURI.getRawPath
        seen.synchronized(seen += s"${exchange.getRequestMethod} $path $body".trim)
        if path.contains("/readers/") then
          val json = s"""{"subject":"bob","mayRead":${path.contains("/shop/")}}""".getBytes("UTF-8")
          exchange.getResponseHeaders.add("Content-Type", "application/json")
          exchange.sendResponseHeaders(200, json.length.toLong)
          exchange.getResponseBody.write(json)
        else exchange.sendResponseHeaders(204, -1)
        exchange.close()
    )
    server.start()

  override def afterAll(): Unit =
    if server != null then server.stop(0)
    Files.deleteIfExists(config): Unit
    previous match
      case Some(p) => sys.props.put("ankka.config", p): Unit
      case None    => sys.props.remove("ankka.config"): Unit

  override def beforeEach(context: BeforeEach): Unit = seen.synchronized(seen.clear())

  private def run(args: String*): (Int, String, String) =
    val out  = ByteArrayOutputStream()
    val err  = ByteArrayOutputStream()
    val url  = s"http://127.0.0.1:${server.getAddress.getPort}"
    val code =
      Main.run(
        args.toVector ++ Vector("--url", url, "--token", "t"),
        PrintStream(out),
        PrintStream(err)
      )
    (code, out.toString("UTF-8").trim, err.toString("UTF-8"))

  test("a member is limited to the projects named, and made a member of every one again") {
    val limited =
      run("organizations", "members", "limit", "acme", "bob", "--project", "shop", "-p", "lab")
    assertEquals(limited._1, 0, limited._3)
    assertEquals(limited._2, "bob is a member of 'acme', limited to shop, lab")
    assertEquals(run("organizations", "members", "unlimit", "acme", "bob")._1, 0)
    assertEquals(
      seen.toVector,
      Vector(
        """PUT /organizations/acme/members/bob/projects {"projects":["shop","lab"]}""",
        "DELETE /organizations/acme/members/bob/projects"
      )
    )
  }

  test("limiting a member names a project; the configured one is never taken for it") {
    assertNotEquals(run("organizations", "members", "limit", "acme", "bob")._1, 0)
    assertEquals(seen.toVector, Vector.empty)
  }

  test("an invitation names the projects it is for, and none unless they are typed") {
    val add = Vector("organizations", "members", "add", "acme", "--email", "bob@example.test")
    assertEquals(run(add*)._1, 0)
    assertEquals(run((add ++ Vector("--project", "shop"))*)._1, 0)
    assertEquals(
      seen.toVector,
      Vector(
        """POST /organizations/acme/members {"email":"bob@example.test"}""",
        """POST /organizations/acme/members {"email":"bob@example.test","projects":["shop"]}"""
      )
    )
  }

  test("an owner refuses acting for people, and admits it again") {
    assert(
      run("organizations", "acting", "refuse", "acme")._2.contains("refuses acting for people")
    )
    assertEquals(run("organizations", "acting", "admit", "acme")._1, 0)
    assertEquals(
      seen.toVector,
      Vector(
        """PUT /organizations/acme/acting {"admitted":false}""",
        """PUT /organizations/acme/acting {"admitted":true}"""
      )
    )
  }

  test("readers answers yes or no, and either is an answer and no failure") {
    assertEquals(run("projects", "readers", "bob", "-p", "shop"), (0, "yes", ""))
    assertEquals(run("projects", "readers", "bob", "-p", "lab"), (0, "no", ""))
    assertEquals(seen.head, "GET /projects/shop/readers/bob")
  }
