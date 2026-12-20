package ankka.controlplane

import com.github.plokhotnyuk.jsoniter_scala.core.{readFromString, writeToString}
import ankka.controlplane.api.*
import ankka.controlplane.api.Wire.given
import ankka.controlplane.deploy.DeployConfig
import ankka.controlplane.tenancy.EdgeSettings
import ankka.http.HttpServer
import ankka.runtime.ProjectionRuntime
import ankka.testkit.{AnkkaTestKit, LogCapturing}

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.time.Duration
import scala.concurrent.duration.DurationInt

/**
 * The installation's limit ceiling where a descriptor meets it, the control plane's routes (feature
 * 070): the scenarios of `features/edge-protection/service-limits.feature` that are about an apply
 * and not about the gateway, over real HTTP. The endpoint reads the settings per request, so a
 * ceiling a case lowers is the one the next apply meets.
 */
class EdgeCeilingSuite extends munit.FunSuite with LogCapturing:

  override val munitTimeout = 4.minutes

  private lazy val identity = TestIdentity()
  private lazy val token    = identity.token("ada", Some("ada@example.test"), expiresIn = 2.hours)

  @volatile private var settings    = EdgeSettings(5, 50)
  private var testKit: AnkkaTestKit = null
  private var url: String           = ""
  private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()

  override def beforeAll(): Unit =
    val server = HttpServer.at("127.0.0.1", 0)(
      ControlPlane.endpoints(
        identity.acl(),
        DeployConfig.default.copy(baseDomain = Some("example.test")),
        auth = Some(identity.config()),
        edge = settings
      )*
    )
    testKit = AnkkaTestKit.start(ControlPlane.components, Seq(ProjectionRuntime(), server))
    url = s"http://127.0.0.1:${server.boundPort.getOrElse(fail("no port"))}"
    assertEquals(send("POST", "/organizations/acme", """{"name":"Acme"}""")._1, 204)
    assertEquals(
      send("POST", "/projects/checkout", """{"name":"Checkout","organizationId":"acme"}""")._1,
      204
    )

  override def afterAll(): Unit =
    if testKit != null then
      identity.stop()
      testKit.stop()

  override def beforeEach(context: BeforeEach): Unit = settings = EdgeSettings(5, 50)

  private def send(method: String, path: String, body: String = ""): (Int, String) =
    val response = http.send(
      HttpRequest
        .newBuilder(URI.create(s"$url$path"))
        .header("Authorization", s"Bearer $token")
        .header("Content-Type", "application/json")
        .method(method, HttpRequest.BodyPublishers.ofString(body))
        .build(),
      HttpResponse.BodyHandlers.ofString()
    )
    (response.statusCode, response.body)

  private def apply(name: String, edge: Option[EdgeSpec]): (Int, String) =
    send(
      "PUT",
      s"/services/checkout/$name",
      writeToString(ServiceDescriptor(name, ServiceSpec("cart:1.0", edge = edge)))
    )

  private def read(name: String): ServiceStatus =
    val (code, body) = send("GET", s"/services/checkout/$name")
    assertEquals(code, 200, body)
    readFromString[ServiceStatus](body)

  private def perMinute(requests: Int) = Some(EdgeSpec(Some(RequestLimit(requests, "minute"))))

  test("a request limit above the installation's limit ceiling is refused when applied") {
    assertEquals(apply("over", perMinute(50))._1, 200)
    val before = read("over")
    for limit <- Vector(
        RequestLimit(51, "minute"),
        RequestLimit(1, "second"),
        RequestLimit(3001, "hour"),
        RequestLimit(51, "hour")
      )
    do
      val (code, body) = apply("over", Some(EdgeSpec(Some(limit))))
      assertEquals(code, 400, s"$limit: $body")
      assert(body.contains("edge.rateLimit of"), body)
      assert(body.contains("ceiling of 50 requests a minute"), body)
    assertEquals(read("over"), before, "a refused apply leaves the service as it was")
  }

  test("a path rule's request limit above the limit ceiling is refused when applied") {
    val edge =
      EdgeSpec(rules = Vector(EdgeRule("/login", rateLimit = Some(RequestLimit(51, "minute")))))
    val (code, body) = apply("rule", Some(edge))
    assertEquals(code, 400, body)
    assert(body.contains("edge.rules[0].rateLimit of 51 requests a minute"), body)
    assert(body.contains("ceiling of 50 requests a minute"), body)
  }

  test("a descriptor whose protection is malformed is refused by the control plane as well") {
    val (code, body) = apply("bad", Some(EdgeSpec(rules = Vector(EdgeRule("login")))))
    assertEquals(code, 400, body)
    assert(body.contains("edge.rules[0].path"), body)
  }

  test(
    "a lowered limit ceiling leaves a service's request limit until its descriptor is next applied"
  ) {
    assertEquals(apply("cart", perMinute(40))._1, 200)
    settings = EdgeSettings(5, 20)
    assertEquals(read("cart").edge.flatMap(_.rateLimit), Some(RequestLimit(40, "minute")))
    val (code, body) = apply("cart", perMinute(40))
    assertEquals(code, 400, body)
    assert(body.contains("ceiling of 20 requests a minute"), body)
    assertEquals(read("cart").edge.flatMap(_.rateLimit), Some(RequestLimit(40, "minute")))
  }

  test("a rollback is an apply: one to a limit over the ceiling is refused") {
    assertEquals(apply("back", perMinute(40))._1, 200)
    assertEquals(apply("back", perMinute(10))._1, 200)
    settings = EdgeSettings(5, 20)
    val (code, body) = send("POST", "/services/checkout/back/rollback", """{"generation":1}""")
    assertEquals(code, 400, body)
    assert(body.contains("ceiling of 20 requests a minute"), body)
    assertEquals(read("back").edge.flatMap(_.rateLimit), Some(RequestLimit(10, "minute")))
  }

  test("a service that states no limit is shown the installation's default, in the listing too") {
    assertEquals(apply("plain", None)._1, 200)
    val one = read("plain").edge.getOrElse(fail("no protection shown"))
    assertEquals((one.rateLimit, one.default), (Some(RequestLimit(5, "minute")), true))
    // A path rule alone leaves the rest of the service on the default.
    val closed = EdgeSpec(rules = Vector(EdgeRule("/a", allowFrom = Some(Vector("::/0")))))
    assertEquals(apply("closed", Some(closed))._1, 200)
    val deadline                         = System.nanoTime() + 30.seconds.toNanos
    var rows: Map[String, ServiceStatus] = Map.empty
    def listed                           = rows.contains("plain") && rows.contains("closed")
    while !listed && System.nanoTime() < deadline do
      rows = readFromString[Vector[ServiceStatus]](send("GET", "/services/checkout")._2)
        .map(s => s.name -> s)
        .toMap
      if !listed then Thread.sleep(200)
    assertEquals(rows("plain").edge, Some(one))
    assertEquals(rows("closed").edge, read("closed").edge)
    assertEquals(
      rows("closed").edge.map(e => (e.default, e.rules.map(_.path))),
      Some((true, Vector("/a")))
    )
  }
