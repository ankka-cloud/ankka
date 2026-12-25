package ankka.testkit

import ankka.http.*
import org.apache.pekko.stream.scaladsl.Source

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.util.concurrent.ConcurrentLinkedQueue
import scala.jdk.CollectionConverters.*

/**
 * `features/endpoint-acls/head.feature`: what a `GET` route answers a `HEAD` request with. The
 * outline's Scala row is run here; every other language's is the conformance suite's, against that
 * SDK's reference.
 */
final class HeadFeatures
    extends GherkinSuite("../../features/endpoint-acls/head.feature")
    with LogCapturing:

  private val ran = ConcurrentLinkedQueue[String]()

  /** Every route the feature names; `GET /orders/{id}` under the ACL its scenario gives it. */
  private final class Orders(stated: Acl) extends HttpEndpoint("/orders"):
    val acl: Acl = Acl.AllowAll
    withAcl(stated) {
      get("/{id}") { (id: String) =>
        ran.add("GET /orders/{id}")
        s"order $id"
      }
    }
    post("/") { () =>
      ran.add("POST /orders")
      "placed"
    }
    sse("/feed") { () =>
      ran.add("GET /orders/feed")
      Source.single("one")
    }
    socket("/events")((_: Socket) => ran.add("SOCKET /orders/events"): Unit)

  private val open    = HttpServer.at("127.0.0.1", 0)(_ => Orders(Acl.AllowAll))
  private val guarded =
    HttpServer.at("127.0.0.1", 0)(_ => Orders(Acl.allowCallers(Callers.service("shop", "web"))))

  private var kit: AnkkaTestKit                     = null
  private var server                                = open
  private var answers: Vector[HttpResponse[String]] = Vector.empty
  private val client                                = HttpClient.newHttpClient()

  override def beforeAll(): Unit = kit = AnkkaTestKit.start(Nil, Seq(open, guarded))
  override def afterAll(): Unit  = if kit != null then kit.stop()

  override def beforeEach(context: BeforeEach): Unit =
    super.beforeEach(context)
    ran.clear()
    server = open
    answers = Vector.empty

  private def send(
      method: String,
      path: String,
      from: Option[String] = None
  ): HttpResponse[String] =
    val port    = server.boundPort.getOrElse(fail("the server is not bound"))
    val request = HttpRequest
      .newBuilder(URI.create(s"http://127.0.0.1:$port$path"))
      .timeout(java.time.Duration.ofSeconds(10))
      .method(method, HttpRequest.BodyPublishers.noBody())
    from.foreach { service =>
      val (name, value) = kit.asCaller(Caller.Service("shop", service))
      request.header(name, value)
    }
    client.send(request.build(), HttpResponse.BodyHandlers.ofString())

  private def handlers: Vector[String] = ran.asScala.toVector

  Given("a service {string} with an HTTP endpoint for the path {string}") { (_: String, _: String) =>
    ()
  }
  Given("the route {string} of {string}")((_: String, _: String) => ())
  Given("the route {string} has an ACL that admits only the service {string}") {
    (route: String, service: String) =>
      assertEquals((route, service), ("GET /orders/{id}", "web"))
      server = guarded
      // Admitted by the ACL it names, so a refusal below is the ACL's and not the route's.
      assertEquals(send("HEAD", "/orders/7", Some("web")).statusCode, 200)
      ran.clear()
  }
  Given("the route {string} of {string}, which answers as a stream") { (_: String, _: String) =>
    assertEquals(send("GET", "/orders/feed").statusCode, 200)
    ran.clear()
  }
  Given("the socket route {string} of {string}")((_: String, _: String) => ())
  Given("a service {string} written in {string} with the route {string}") {
    (_: String, language: String, _: String) =>
      assume(
        language == "Scala",
        s"the $language row is the conformance case http.head-as-get, against the $language reference"
      )
  }

  When("a caller sends a {string} request to {string}") { (method: String, path: String) =>
    answers = Vector(send(method, path))
  }
  When("the service {string} sends a {string} request to {string}") {
    (service: String, method: String, path: String) =>
      answers = Vector(send(method, path, Some(service)))
  }
  When("a caller sends a {string} request to {string} and to {string}") {
    (method: String, one: String, other: String) =>
      answers = Vector(send(method, one), send(method, other))
  }

  private def headers(answer: HttpResponse[String]) =
    answer.headers.map.asScala.toMap - "date"

  Then("the request is answered as a {string} request to {string} is answered") {
    (method: String, path: String) =>
      val asked = send(method, path)
      assert(asked.body.nonEmpty, "the GET answers a body, or nothing is shown by its absence")
      assertEquals(answers.map(_.statusCode), Vector(asked.statusCode))
      assertEquals(headers(answers.head), headers(asked))
  }
  Then("the answer has no body")(() => assertEquals(answers.map(_.body), Vector("")))
  Then("{string} is refused")((_: String) => assertEquals(answers.map(_.statusCode), Vector(403)))
  Then("no handler runs")(() => assertEquals(handlers, Vector.empty))
  Then("the handler of {string} is run")((route: String) => assertEquals(handlers, Vector(route)))
  Then("the caller is told the path does not have that method") { () =>
    assertEquals(answers.map(_.statusCode), Vector(405))
    assertEquals(handlers, Vector.empty)
  }
  Then("the caller is told each path does not have that method") { () =>
    assertEquals(answers.map(_.statusCode), Vector(405, 405))
    assertEquals(handlers, Vector.empty)
  }
