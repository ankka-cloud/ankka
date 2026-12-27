package ankka.testkit

import ankka.http.*
import ankka.sdk.ServiceRef
import com.sun.net.httpserver.HttpServer as Stand
import com.typesafe.config.ConfigFactory

import java.net.{InetSocketAddress, URI}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters.*

/** A whole service telling its control plane what it changed under a leave (feature 074, R10). */
class ChangeReportingSuite extends munit.FunSuite with LogCapturing:

  private object Tokens extends TokenAuthenticator:
    def authorizationServers: Vector[String]         = Vector.empty
    def apply(context: RequestContext): AuthDecision = AuthDecision.Unauthenticated("realm=\"c\"")

  private final class Changes extends HttpEndpoint("/changes"):
    val acl: Acl = Acl.Authenticate(Tokens)
    changingForPerson(post("/")(() => "made"))
    post("/unmarked")(() => "made")

  private val reports = ConcurrentLinkedQueue[String]()
  private val plane   = Stand.create(InetSocketAddress("127.0.0.1", 0), 0)
  plane.createContext(
    "/leaves/changes",
    exchange =>
      reports.add(String(exchange.getRequestBody.readAllBytes(), UTF_8))
      exchange.sendResponseHeaders(204, -1)
      exchange.close()
  )

  override def beforeAll(): Unit = plane.start()
  override def afterAll(): Unit  = plane.stop(0)

  private def running(every: String)(body: AnkkaTestKit => Unit): Unit =
    val kit = AnkkaTestKit.start(
      Seq.empty,
      Seq(HttpServer.at("127.0.0.1", 0)(_ => Changes())),
      settings = ConfigFactory.parseString(
        s"""ankka.controlplane.url = "http://127.0.0.1:${plane.getAddress.getPort}"
           |ankka.leaves.changes-report-interval = $every
           |ankka.service { name = core, project = shop }""".stripMargin
      )
    )
    try body(kit)
    finally kit.stop()

  private def change(kit: AnkkaTestKit, path: String = "/changes", status: Int = 200): Unit =
    val base           = kit.service.boundAddresses.find(_.startsWith("http")).get
    val (name, header) = kit.asActing(
      "ada",
      "meetings",
      "smith",
      "meeting-43",
      changesAt = Seq(ServiceRef("shop", "core"))
    )
    val request = HttpRequest
      .newBuilder(URI.create(s"$base$path"))
      .header(name, header)
      .POST(HttpRequest.BodyPublishers.noBody())
      .build()
    val answer = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
    assertEquals(answer.statusCode, status, answer.body)

  private def told = reports.asScala.toVector

  test("it is told while the service runs, and only when something moved") {
    reports.clear()
    running("200ms") { kit =>
      change(kit)
      val deadline = System.nanoTime() + 20_000_000_000L
      while told.isEmpty && System.nanoTime() < deadline do Thread.sleep(20)
      assertEquals(told.size, 1)
      assert(
        told.head.contains(""""leave":"leave-meeting-43","answered":1,"refused":0"""),
        told.head
      )
      Thread.sleep(1000)
      assertEquals(told.size, 1, "nothing moved")
    }
  }

  test("a request the leave's own rules refused is told of as refused") {
    reports.clear()
    running("200ms") { kit =>
      change(kit, "/changes/unmarked", status = 403)
      val deadline = System.nanoTime() + 20_000_000_000L
      while told.isEmpty && System.nanoTime() < deadline do Thread.sleep(20)
      assert(told.headOption.exists(_.contains(""""answered":0,"refused":1""")), told.toString)
    }
  }

  test("what was not yet told when the service stops is told as it stops") {
    reports.clear()
    running("1h") { kit =>
      change(kit)
      change(kit)
      assertEquals(told, Vector.empty)
    }
    val deadline = System.nanoTime() + 20_000_000_000L
    while told.isEmpty && System.nanoTime() < deadline do Thread.sleep(20)
    assertEquals(told.size, 1)
    assert(told.head.contains(""""answered":2,"refused":0"""), told.head)
  }
