package ankka.sidecar.leaves

import ankka.auth.oidc.{Oidc, OidcConfig, OidcVerifier, TestIssuer}
import ankka.http.*
import ankka.runtime.ServiceIdentity
import ankka.runtime.leaves.LeaveDesk
import ankka.sdk.{LeaveOutcome, LeaveRefused, LeaveTerms, ServiceRef}
import ankka.sidecar.LocalDesk
import ankka.testkit.{AnkkaTestKit, GherkinSuite, LogCapturing}
import com.typesafe.config.ConfigFactory

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

/**
 * `features/leaves/languages.feature`. The Scala rows are run here: "orders" and "smith" are two
 * services, each its own runtime, and the desk stands for the control plane between them. Every
 * other language's row is a case of `ConformanceSuite` against that language's reference, named in
 * `held`.
 */
final class LeaveLanguagesFeatures
    extends GherkinSuite("../features/leaves/languages.feature")
    with LogCapturing:

  override val munitTimeout = 3.minutes

  /** What holds the other rows of the scenario a step belongs to. */
  private def row(language: String, held: String): Unit =
    val run = language match
      case "Java" => "sbt -Dankka.conformance.reference=java 'sidecar/testOnly *.ConformanceSuite'"
      case "Kotlin"     => "sdks/kotlin: ./gradlew :samples:reference:conformance"
      case "Python"     => "sdks/python: uv run conformance"
      case "TypeScript" => "sdks/typescript: npm run conformance"
      case "Go"         => "sdks/go/examples/shopping-cart: go run ./cmd/conformance"
      case "Rust"       => "sdks/rust: ./conformance.sh"
      case other        => other
    assume(language == "Scala", s"the $language row is the conformance case $held ($run)")

  private val issuer = TestIssuer(name = "ankka", defaultAudience = "ankka")
  private val desk   = LeaveDesk.serve("127.0.0.1", 0)

  private val people: Acl =
    val config = OidcConfig(Vector(issuer.asIssuer()))
    Oidc.authenticate(new OidcVerifier(config, _ => issuer.keySource()), config.realm)

  private final case class Told(route: String, principal: Principal)
  private val told = ConcurrentLinkedQueue[Told]()

  private final class Orders extends HttpEndpoint("/orders"):
    val acl: Acl                           = people
    private def ran(route: String): String =
      told.add(Told(route, principal)): Unit
      route
    get("/")(() => ran("GET /orders"))
    post("/")(() => ran("POST /orders"))
    refusingActingServices(get("/mine")(() => ran("GET /orders/mine")))
    onlyReading(post("/search")(() => ran("POST /orders/search")))

  private final class Core extends HttpEndpoint("/"):
    val acl: Acl                           = people
    private def ran(route: String): String =
      told.add(Told(route, principal)): Unit
      route
    changingForPerson(post("/changes")(() => ran("POST /changes")))
    post("/settings")(() => ran("POST /settings"))

  private val server     = HttpServer.at("127.0.0.1", 0)(_ => Orders())
  private val coreServer = HttpServer.at("127.0.0.1", 0)(_ => Core())

  /** Where each service that is asked something answers. */
  private def portOf(route: String): Int =
    if route.endsWith("/changes") || route.endsWith("/settings") then coreServer.boundPort.get
    else server.boundPort.get

  private var orders: AnkkaTestKit = null
  private var core: AnkkaTestKit   = null
  private var smith: AnkkaTestKit  = null

  override def beforeAll(): Unit =
    val settings = LocalDesk.configured(ConfigFactory.empty, Some(desk))
    orders = AnkkaTestKit.start(Nil, Seq(server), settings = settings)
    core = AnkkaTestKit.start(
      Nil,
      Seq(coreServer),
      serviceIdentity = ServiceIdentity.local("core"),
      settings = settings
    )
    smith = AnkkaTestKit.start(
      Nil,
      Nil,
      serviceIdentity = ServiceIdentity.local("smith"),
      localServices = Map(
        "orders" -> s"http://127.0.0.1:${server.boundPort.get}",
        "core"   -> s"http://127.0.0.1:${coreServer.boundPort.get}"
      ),
      settings = settings
    )

  override def afterAll(): Unit =
    if smith != null then smith.stop()
    if core != null then core.stop()
    if orders != null then orders.stop()
    desk.stop()
    issuer.stop()

  private def leaves = smith.service.services.leaves

  private var code     = ""
  private var leave    = ""
  private var answered = Map.empty[String, (Int, String)]

  override def beforeEach(context: BeforeEach): Unit =
    super.beforeEach(context)
    told.clear()
    declared = Vector.empty
    code = ""
    leave = ""
    answered = Map.empty

  private def ask(reference: String): Unit = code = leaves.ask(LeaveTerms(reference)).code
  private def askChanging(service: String, reference: String): Unit =
    code = leaves.ask(LeaveTerms.changing(Seq(ServiceRef("local", service)), reference)).code
  private def give(person: String): Unit =
    leave = desk.desk.give(code, person, Some(issuer.issuer)).id

  private def send(route: String): Unit =
    val Array(method, path) = route.split(' ')
    val request             = HttpRequest
      .newBuilder(URI.create(s"http://127.0.0.1:${portOf(route)}$path"))
      .timeout(java.time.Duration.ofSeconds(30))
      .header("Authorization", s"Bearer ${leaves.token(leave).value}")
      .method(method, HttpRequest.BodyPublishers.noBody())
      .build()
    val answer = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
    answered += route -> (answer.statusCode, answer.body)

  private def handlers: Vector[Told] = told.asScala.toVector

  Given("the installation's issuer signs tokens for the audience of the installation")(() => ())
  Given("{string} is a member of the organization {string}")((_: String, _: String) => ())

  // ── "orders" in the language ──────────────────────────────────────────────

  private var language = ""

  /** The routes a scenario declares, in its order. */
  private var declared = Vector.empty[String]

  Given("a service {string} written in {string} that lists the installation's issuer") {
    (_: String, written: String) => language = written
  }
  Given("an authenticated route {string} of {string}") { (route: String, _: String) =>
    declared :+= route
    if route == "GET /orders" then
      row(language, "http.acting-principal and http.acting-none-for-a-person")
  }
  Given("an authenticated route {string} of {string} that refuses acting services") {
    (_: String, _: String) => row(language, "http.acting-refused-by-route")
  }
  Given("an authenticated route {string} of {string} that is marked as only reading") {
    (route: String, _: String) =>
      declared :+= route
      row(language, "http.only-reads-opens-post and http.read-only-refuses-post")
  }
  Given("{string} has given the service {string} a read-only leave with the reference {string}") {
    (person: String, _: String, reference: String) =>
      ask(reference)
      give(person)
  }

  When("{string} sends a request to the route {string} with a token under the leave") {
    (_: String, route: String) => send(route)
  }
  When("{string} sends a request to each route with a token under the leave") { (_: String) =>
    declared.foreach(send)
  }

  Then("the handler is told a principal whose subject is {string}") { (subject: String) =>
    assertEquals(handlers.map(_.principal.subject), Vector(subject), answered.toString)
  }
  Then("the handler reads the acting service as {string} and the reference {string}") {
    (service: String, reference: String) =>
      assertEquals(
        handlers.map(_.principal.acting.map(a => (a.service, a.reference))),
        Vector(Some((service, reference)))
      )
  }
  Then("{string} is refused") { (_: String) =>
    assertEquals(answered.values.map(_._1).toVector, Vector(403), answered.toString)
  }
  Then("no handler runs")(() => assertEquals(handlers, Vector.empty))
  Then("the handler of {string} is run") { (route: String) =>
    assertEquals(answered(route), (200, route))
    assertEquals(handlers.map(_.route), Vector(route))
  }
  Then("{string} is refused the route {string}, and the refusal says that the leave is read only") {
    (_: String, route: String) =>
      val (status, said) = answered(route)
      assertEquals(status, 403)
      assert(said.contains("the leave is read only"), said)
  }

  // ── "core" in the language, under a leave that allows changes (feature 074) ──

  Given("an authenticated route {string} of {string} that is marked as changing for a person") {
    (route: String, _: String) =>
      declared :+= route
      row(
        language,
        "http.change-opens-marked, http.change-refuses-unmarked and http.acting-allows-changes"
      )
  }
  Given(
    "{string} has given the service {string} a leave that allows changes at {string} with the " +
      "reference {string}"
  ) { (person: String, _: String, service: String, reference: String) =>
    askChanging(service, reference)
    give(person)
  }
  Given(
    "a service {string} that lists the installation's issuer, with an authenticated route " +
      "{string} that is marked as changing for a person"
  )((_: String, _: String) => ())
  When("{string} asks for a leave that allows changes at {string} with the reference {string}") {
    (_: String, service: String, reference: String) => askChanging(service, reference)
  }
  Then(
    "{string} is refused the route {string}, and the refusal says that the route is not marked " +
      "as changing for a person"
  ) { (_: String, route: String) =>
    val (status, said) = answered(route)
    assertEquals(status, 403)
    assert(said.contains("not marked as changing for a person"), said)
  }
  Then(
    "the handler reads the acting service as {string}, the reference {string} and that the leave " +
      "allows changes"
  ) { (service: String, reference: String) =>
    assertEquals(
      handlers.map(_.principal.acting.map(a => (a.service, a.reference, a.allowsChanges))),
      Vector(Some((service, reference, true)))
    )
  }

  // ── "smith" in the language ───────────────────────────────────────────────

  Given("a service {string} written in {string} that declares that it acts for people") {
    (_: String, language: String) =>
      row(
        language,
        "leave.ask-and-outcome, leave.token, leave.call-under, leave.end or " +
          "leave.ask-change-and-call"
      )
  }
  Given(
    "a service {string} that lists the installation's issuer, with an authenticated route {string}"
  )((_: String, _: String) => ())
  Given("{string} has given {string} a read-only leave with the reference {string}") {
    (person: String, _: String, reference: String) =>
      ask(reference)
      give(person)
  }

  When("{string} asks for a read-only leave with the reference {string}") {
    (_: String, reference: String) =>
      ask(reference)
      assertEquals(leaves.outcome(code), LeaveOutcome.Open)
  }
  When("{string} gives the leave")((person: String) => give(person))
  When("{string} calls the route {string} of {string} under the leave") {
    (_: String, route: String, service: String) =>
      val Array(method, path) = route.split(' ')
      val answer              = leaves
        .acting(leave)
        .service(service)
        .request(method, path, None, None, Nil)
      assertEquals(answer.status, 200, String(answer.body))
  }
  When("{string} ends the leave") { (_: String) =>
    // It was given one until now, so the refusal below is the end's.
    assert(leaves.token(leave).value.nonEmpty)
    leaves.end(leave)
  }

  Then("{string} learns that the leave was given by {string}, and its bound") {
    (_: String, person: String) =>
      leaves.outcome(code) match
        case LeaveOutcome.Given(id, by, bound, _, _) =>
          assertEquals((id, by.subject), (leave, person))
          assert(bound.isAfter(java.time.Instant.now()), bound.toString)
        case other => fail(other.toString)
  }
  Then("{string} is given a token under the leave") { (_: String) =>
    val token  = leaves.token(leave).value
    val claims = String(java.util.Base64.getUrlDecoder.decode(token.split('.')(1)), "UTF-8")
    assert(claims.contains(leave) && claims.contains("\"sub\":\"ada\""), claims)
  }
  Then("{string} is refused a token under the leave") { (_: String) =>
    val refused = intercept[LeaveRefused](leaves.token(leave))
    assert(refused.getMessage.contains("ended by the service"), refused.getMessage)
  }
