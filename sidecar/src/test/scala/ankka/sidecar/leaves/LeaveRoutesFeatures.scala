package ankka.sidecar.leaves

import ankka.auth.oidc.{Oidc, OidcConfig, OidcVerifier, TestIssuer}
import ankka.core.{Done, EntityId}
import ankka.fixtures.v1.cart.*
import ankka.grpc.{GrpcEndpoint, GrpcServer}
import ankka.http.*
import ankka.mcp.McpEndpoint
import ankka.runtime.leaves.{LeaveDesk, LeaveWire}
import ankka.runtime.{Database, Observability, SqlFragment}
import ankka.sidecar.{ClientRequestLedger, LocalDesk}
import ankka.testkit.{AnkkaTestKit, GherkinSuite, LogCapturing, TestSocket}
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.cbor.CBORFactory
import com.typesafe.config.ConfigFactory
import io.grpc.stub.MetadataUtils
import io.grpc.{ClientInterceptors, ManagedChannelBuilder, Metadata, Status}
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.stream.scaladsl.Source

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.file.{Files, Path}
import java.time.{Clock, Duration, Instant, ZoneOffset}
import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.duration.*
import scala.concurrent.{Await, Future}
import scala.jdk.CollectionConverters.*
import scala.util.Try

/**
 * `features/leaves/routes.feature`: a service's authenticated routes, asked by a service acting for
 * a person. The desk stands for the control plane that signs the tokens, the test issuer for the
 * one the person signs in with, and each service of the feature is a server of its own in one
 * runtime, verifying tokens as a deployed one does. It runs here because this is the project that
 * sees the test kit, `auth-oidc`'s issuer, gRPC and MCP.
 */
final class LeaveRoutesFeatures
    extends GherkinSuite("../features/leaves/routes.feature")
    with LogCapturing:

  override val munitTimeout = 3.minutes

  private val issuer    = TestIssuer(name = "ankka", defaultAudience = "ankka")
  private val customers =
    TestIssuer("https://auth.example.test/realms/customers", "customers", "shop")

  private def listing(who: TestIssuer): Acl =
    val config = OidcConfig(Vector(who.asIssuer()))
    Oidc.authenticate(new OidcVerifier(config, _ => who.keySource()), config.realm)

  private val people = listing(issuer)

  /** The desk's clock, which a scenario sets back so a token's five minutes are nearly over. */
  private object clock extends Clock:
    @volatile var behind: Duration             = Duration.ZERO
    def instant(): Instant                     = Instant.now().minus(behind)
    def getZone                                = ZoneOffset.UTC
    override def withZone(z: java.time.ZoneId) = this
  private val desk = LeaveDesk.serve("127.0.0.1", 0, clock = clock)

  /** What a handler was told, by the route that ran it. */
  private final case class Told(route: String, principal: Option[Principal])
  private val told = ConcurrentLinkedQueue[Told]()

  private final class Orders(clients: EndpointClients) extends HttpEndpoint("/orders"):
    val acl: Acl                           = people
    private def ran(route: String): String =
      told.add(Told(route, request.principal)): Unit
      route
    get("/")(() => ran("GET /orders"))
    get("/{id}")((_: String) => ran("GET /orders/{id}"))
    post("/")(() => ran("POST /orders"))
    put("/{id}")((_: String) => ran("PUT /orders/{id}"))
    patch("/{id}")((_: String) => ran("PATCH /orders/{id}"))
    delete("/{id}")((_: String) => ran("DELETE /orders/{id}"))
    refusingActingServices(get("/mine")(() => ran("GET /orders/mine")))
    onlyReading {
      post("/search")(() => ran("POST /orders/search"))
      get("/{id}/viewed") { (id: String) =>
        ran("GET /orders/{id}/viewed"): Unit
        clients.componentClient
          .forEventSourcedEntity(EntityId(id))
          .call(ClientRequestLedger.add)
          .invoke(1)
      }
    }
    withAcl(Acl.allowCallers(Callers.service("billing"))) {
      get("/internal")(() => ran("GET /orders/internal"))
    }
    sse("/feed") { () =>
      ran("GET /orders/feed"): Unit
      Source.tick(0.millis, 100.millis, "tick")
    }
    socket("/events")((_: Socket) => ran("SOCKET /orders/events"): Unit)

  /** The feature's `OrderService`: `Find` is the fixture's GetCart, `Place` its AddItem. */
  private final class OrderService extends GrpcEndpoint(CartServiceGrpc.SERVICE):
    val acl: Acl = people
    onlyReading {
      unary(CartServiceGrpc.METHOD_GET_CART) { r =>
        told.add(Told("Find", call.principal)): Unit
        Cart(r.cartId)
      }
    }
    unary(CartServiceGrpc.METHOD_ADD_ITEM) { r =>
      told.add(Told("Place", call.principal)): Unit
      Cart(r.cartId)
    }

  /** `ChangeService` of `changing.feature`: `Confirm` marked, `Discard` not. */
  private final class ChangeConfirm extends GrpcEndpoint(OrderServiceGrpc.SERVICE):
    val acl: Acl = people
    changingForPerson {
      unary(OrderServiceGrpc.METHOD_GET_ORDER) { _ =>
        told.add(Told("Confirm", call.principal)): Unit
        Order()
      }
    }

  private final class OrderTools extends McpEndpoint("/mcp"):
    val acl: Acl = people
    tool("list_orders").describedAs("Lists the orders").handle { () =>
      told.add(Told("list_orders", request.principal)): Unit
      "none"
    }: Unit

  private final class Single(path: String, listed: Acl) extends HttpEndpoint(path):
    val acl: Acl = listed
    get("/") { () =>
      told.add(Told(s"GET $path", request.principal)): Unit
      path
    }

  private var kit: AnkkaTestKit = null
  private val directory: Path   = Files.createTempDirectory("acting")
  private val orders            = HttpServer.at("127.0.0.1", 0)(Orders(_), _ => OrderTools())
  // Of the organization "globex", as the operator would have told it.
  private lazy val results =
    val file = directory.resolve(ActingFile.FileName)
    Files.writeString(file, """{"organization":"globex","refused":false}"""): Unit
    HttpServer
      .at("127.0.0.1", 0)(_ => Single("/results", people))
      .withActing(ActingFile(file, 1.second))
  private val ledger = HttpServer.at("127.0.0.1", 0)(_ => Single("/ledger", listing(customers)))
  private val grpc   = GrpcServer.at("127.0.0.1", 0)(_ => OrderService(), _ => ChangeConfirm())

  override def beforeAll(): Unit =
    kit = AnkkaTestKit.start(
      Seq(ClientRequestLedger.descriptor),
      Seq(orders, results, ledger, grpc),
      settings = LocalDesk.configured(ConfigFactory.empty, Some(desk))
    )

  override def afterAll(): Unit =
    if kit != null then kit.stop()
    desk.stop()
    issuer.stop()
    customers.stop()

  // ── one scenario ──────────────────────────────────────────────────────────

  private var leaves               = Map.empty[String, String]
  private var token                = ""
  private var answered             = (0, "")
  private var stream: Future[Long] = Future.successful(0L)
  private var refusals             = Vector.empty[String]
  private var grpcSaid             = Map.empty[String, Status]

  private val client = HttpClient.newHttpClient()

  override def beforeEach(context: BeforeEach): Unit =
    told.clear()
    clock.behind = Duration.ZERO
    leaves = Map.empty
    token = ""
    answered = (0, "")
    refusals = Vector.empty
    grpcSaid = Map.empty

  private val smith = LocalCallers.header(Caller.Service("meetings", "smith"))

  private def ask(reference: String, organizations: Option[Vector[String]]): String =
    ask(LeaveWire.Terms(organizations = organizations, reference = reference))

  private def ask(terms: LeaveWire.Terms): String =
    val said = desk.desk.answer(
      "POST",
      "/leaves",
      name => Option.when(name == smith._1)(smith._2),
      com.github.plokhotnyuk.jsoniter_scala.core.writeToArray(terms)(using termsCodec)
    )
    assertEquals(said.status, 201, said.json)
    desk.desk.requests.last.code

  private def termsCodec = summon[
    com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec[LeaveWire.Terms]
  ](using LeaveWire.given_JsonValueCodec_Terms)

  private def give(reference: String, organizations: Option[Vector[String]] = None): Unit =
    val leave = desk.desk.give(ask(reference, organizations), "ada", Some(issuer.issuer))
    leaves += reference -> leave.id

  private def take(reference: String = "meeting-42"): String =
    val said = desk.desk.answer(
      "POST",
      s"/leaves/${leaves(reference)}/token",
      name => Option.when(name == smith._1)(smith._2),
      Array.emptyByteArray
    )
    assertEquals(said.status, 200, said.json)
    "\"token\":\"([^\"]+)\"".r.findFirstMatchIn(said.json).map(_.group(1)).get

  private def at(server: HttpServer): String =
    s"127.0.0.1:${server.boundPort.getOrElse(fail("not bound"))}"

  private def carrying(
      method: String,
      path: String,
      bearer: String,
      server: HttpServer = orders,
      asService: Boolean = true,
      body: String = ""
  ): HttpRequest =
    val built = HttpRequest
      .newBuilder(URI.create(s"http://${at(server)}$path"))
      .timeout(Duration.ofSeconds(30))
      .header("Authorization", s"Bearer $bearer")
      .method(method, HttpRequest.BodyPublishers.ofString(body))
    if asService then built.header(smith._1, smith._2): Unit
    built.build()

  private def send(
      route: String,
      bearer: String,
      server: HttpServer = orders,
      asService: Boolean = true
  ): Unit =
    val Array(method, path) = route.split(' ')
    val sent                =
      carrying(method, path.replace("{id}", scenarioId), bearer, server, asService)
    val answer = client.send(sent, HttpResponse.BodyHandlers.ofString())
    answered = (answer.statusCode, answer.body)
    answer.headers.firstValue("www-authenticate").ifPresent(c => challenge = c)

  private var challenge = ""

  private def handlers: Vector[Told] = told.asScala.toVector

  private def principal: Principal =
    handlers.lastOption.flatMap(_.principal).getOrElse(fail(s"no handler was run: $answered"))

  // ── the world ─────────────────────────────────────────────────────────────

  Given("the projects {string} and {string} of the organization {string}") {
    (_: String, _: String, _: String) => ()
  }
  Given("a deployed service {string} in {string} that declares that it acts for people") {
    (_: String, _: String) => ()
  }
  Given("a deployed service {string} in {string} that lists the installation's issuer") {
    (_: String, _: String) => ()
  }
  Given("an authenticated route {string} of {string}")((_: String, _: String) => ())
  Given("an authenticated route {string} of {string} that refuses acting services") {
    (_: String, _: String) => ()
  }
  Given("an authenticated route {string} of {string} that is marked as only reading") {
    (_: String, _: String) => ()
  }
  Given(
    "an authenticated route {string} of {string} that is marked as only reading and whose handler records an event"
  )((_: String, _: String) => ())
  Given("an authenticated route {string} of {string}, which answers as a stream") {
    (_: String, _: String) => ()
  }
  Given("a route {string} of {string} whose ACL admits only the service {string}") {
    (_: String, _: String, _: String) => ()
  }
  Given("no grant to {string} on any route of {string}")((_: String, _: String) => ())
  Given("{string} has given {string} a read-only leave with the reference {string}") {
    (_: String, _: String, reference: String) => give(reference)
  }
  Given(
    "{string} has given {string} a read-only leave with the reference {string} that reaches the organization {string}"
  ) { (_: String, _: String, reference: String, organization: String) =>
    give(reference, Some(Vector(organization)))
  }
  Given(
    "a deployed service {string} of the organization {string} that lists the installation's issuer, with an authenticated route {string}"
  )((_: String, _: String, _: String) => ())
  Given(
    "a deployed service {string} in {string} that lists only the issuer {string}, with an authenticated route {string}"
  )((_: String, _: String, _: String, _: String) => ())
  Given(
    "{string} has a gRPC endpoint for the service definition {string} whose ACL admits tokens, with the method {string} marked as only reading"
  )((_: String, _: String, _: String) => ())
  Given(
    "{string} has a socket route {string} and an MCP endpoint with the tool {string}, each of whose ACL admits tokens"
  ) { (_: String, _: String, _: String) =>
    // Each admits the person's own token, so a refusal below is the leave's and nothing else's.
    val own                = issuer.token("ada")
    val (socket, tools, _) = presented(own)
    assert(socket.isRight && tools._1 == 200, s"$socket $tools")
    assertEquals(
      handlers.map(_.route).toSet,
      Set("Find", "Place", "Confirm", "SOCKET /orders/events", "list_orders")
    )
    told.clear()
  }
  Given("a trace is kept of every request to {string}")((_: String) => ())

  // ── a request ─────────────────────────────────────────────────────────────

  Given("{string} has taken a token under the leave")((_: String) => token = take())
  When("{string} sends a request to the route {string} with that token") {
    (_: String, route: String) => send(route, token)
  }
  When("{string} sends a request to the route {string} with a token under the leave") {
    (_: String, route: String) => send(route, take())
  }
  When(
    "{string} sends a request to the route {string} of {string} with a token under the leave with the reference {string}"
  )((_: String, route: String, _: String, reference: String) =>
    send(route, take(reference), results)
  )
  When("{string} sends a request to the route {string} of {string} with a token under the leave") {
    (_: String, route: String, _: String) => send(route, take(), ledger)
  }
  When("{string} sends a request to the route {string} with her own token") {
    (person: String, route: String) => send(route, issuer.token(person), asService = false)
  }
  When("{string} sends a {string} request to {string} with a token under the leave") {
    (_: String, method: String, path: String) => send(s"$method $path", take())
  }
  Then("a request from {string} to the route {string} with her own token is served") {
    (person: String, route: String) =>
      send(route, issuer.token(person), asService = false)
      assertEquals(answered, (200, route))
      told.clear()
  }

  // ── what came of it ───────────────────────────────────────────────────────

  Then("the handler is run") { () =>
    assertEquals(handlers.size, 1, answered.toString)
    assertEquals(answered._1, 200)
  }
  Then("no handler runs")(() => assertEquals(handlers, Vector.empty))
  Then("the handler is told a principal whose subject is {string}") { (subject: String) =>
    assertEquals(principal.subject, subject)
  }
  Then("the handler reads the acting service as {string} of the project {string}") {
    (service: String, project: String) =>
      assertEquals(principal.acting.map(a => (a.service, a.project)), Some((service, project)))
  }
  Then("the handler reads the reference {string} and that the leave is read only") {
    (reference: String) =>
      assertEquals(principal.acting.map(a => (a.reference, a.readOnly)), Some((reference, true)))
  }
  Then("the handler reads that there is no acting service")(() =>
    assertEquals(principal.acting, None)
  )
  Then("{string} is refused")((_: String) => assertEquals(answered._1, 403, answered.toString))
  Then("the refusal says that the leave is read only") { () =>
    assert(answered._2.contains("the leave is read only"), answered._2)
  }
  Then("the request is challenged") { () =>
    assertEquals(answered._1, 401, answered.toString)
    assert(challenge.startsWith("Bearer"), challenge)
  }
  Then("{string} holds no grant on any route of {string}") { (_: String, _: String) =>
    // Nothing granted it anything, and what admits by calling workload still refuses it.
    send("GET /orders/internal", take())
    assertEquals(answered._1, 403)
  }

  // ── a method, a socket and a tool ─────────────────────────────────────────

  private def presented(bearer: String) =
    val channel = ManagedChannelBuilder
      .forAddress("127.0.0.1", grpc.boundPort.getOrElse(fail("gRPC is not bound")))
      .usePlaintext()
      .build()
    try
      val metadata = Metadata()
      metadata.put(
        Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER),
        s"Bearer $bearer"
      )
      val channelWith =
        ClientInterceptors.intercept(channel, MetadataUtils.newAttachHeadersInterceptor(metadata))
      val stub                 = CartServiceGrpc.blockingStub(channelWith)
      def status(call: => Any) = Try(call).fold(Status.fromThrowable, _ => Status.OK)
      val changes              = OrderServiceGrpc.blockingStub(channelWith)
      grpcSaid = Map(
        "Find"    -> status(stub.getCart(GetCartRequest("c1"))),
        "Place"   -> status(stub.addItem(AddItemRequest("c1"))),
        "Confirm" -> status(changes.getOrder(GetOrderRequest()))
      )
    finally channel.shutdownNow(): Unit
    val socket = TestSocket.open(
      s"ws://${at(orders)}/orders/events",
      Map("Authorization" -> s"Bearer $bearer"),
      Nil
    )
    // The handler returns at once, so the socket's close says it ran.
    socket.foreach(_.receive())
    val call = HttpRequest
      .newBuilder(URI.create(s"http://${at(orders)}/mcp"))
      .header("Authorization", s"Bearer $bearer")
      .header("Content-Type", "application/json")
      .header("Accept", "application/json, text/event-stream")
      .POST(
        HttpRequest.BodyPublishers.ofString(
          """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"list_orders","arguments":{}}}"""
        )
      )
      .build()
    val tool = client.send(call, HttpResponse.BodyHandlers.ofString())
    (socket, (tool.statusCode, tool.body), grpcSaid)

  private var socketOpened = false

  When("{string} presents a token under the leave to each") { (_: String) =>
    val (socket, tool, methods) = presented(take())
    socketOpened = socket.isRight
    assertEquals(tool._1, 403, tool.toString)
    val overHttp = client.send(
      carrying("GET", "/orders/events", take()),
      HttpResponse.BodyHandlers.ofString()
    )
    assert(overHttp.statusCode >= 400, overHttp.body)
    refusals = Vector(tool._2, methods("Place").getDescription)
  }
  Then("the call to the method {string} of {string} ends with the status {string}") {
    (method: String, _: String, status: String) =>
      val expected = status.toUpperCase.replace(' ', '_')
      assertEquals(grpcSaid(method).getCode.toString, expected, grpcSaid(method).toString)
  }
  Then("the socket is not opened and the tool {string} is not run") { (_: String) =>
    assert(!socketOpened)
    assertEquals(handlers.map(_.route), Vector("Find"))
  }
  Then("each refusal says that the leave is read only") { () =>
    refusals.foreach(r => assert(r.contains("the leave is read only"), r))
  }

  // ── a stream ──────────────────────────────────────────────────────────────

  Given("{string} is being answered a stream by {string} with a token under the leave") {
    (_: String, route: String) =>
      // Taken as if almost five minutes ago: three seconds of its life are left.
      clock.behind = Duration.ofSeconds(297)
      val bearer = take()
      val opened = client.send(
        carrying("GET", route.split(' ')(1), bearer),
        HttpResponse.BodyHandlers.ofInputStream()
      )
      assertEquals(opened.statusCode, 200)
      val started = System.nanoTime()
      val body    = opened.body
      assert(body.read() >= 0, "the stream was empty")
      stream = Future {
        while Try(body.read()).getOrElse(-1) >= 0 do ()
        (System.nanoTime() - started) / 1_000_000
      }(using scala.concurrent.ExecutionContext.global)
  }
  When("{string} minutes have passed since the token was issued")((_: String) => Thread.sleep(3000))
  Then("the stream is ended") { () =>
    // Ended by the token's end, and not at once: it was being answered until then.
    val lasted = Await.result(stream, 10.seconds)
    assert(lasted > 1000 && lasted < 8000, s"$lasted ms")
  }

  // ── the record ────────────────────────────────────────────────────────────

  /** The one event the handler recorded, as its journal record holds it. */
  private def event: com.fasterxml.jackson.databind.JsonNode =
    given ActorSystem[?] = kit.service.system
    Await
      .result(
        Database().query(
          SqlFragment.raw(
            s"SELECT event_payload FROM event_journal WHERE persistence_id = 'request-ledger|$scenarioId'"
          )
        )(r => r.get("event_payload", classOf[Array[Byte]])),
        10.seconds
      )
      .headOption
      .map(ObjectMapper(CBORFactory()).readTree(_))
      .getOrElse(fail(s"no event was recorded: $answered"))

  Then("the attribution of the event names {string}") { (person: String) =>
    assertEquals(event.path("attribution").asText, person)
  }
  Then("the attribution names the acting service {string} of {string} and the reference {string}") {
    (service: String, project: String, reference: String) =>
      assertEquals(
        event.path("acting").asText,
        s"service:$project/$service ${leaves(reference)} $reference"
      )
  }

  private def traced =
    Iterator
      .continually {
        Thread.sleep(50)
        Observability(kit.service.system).recorder
          .snapshot()
          .find(_.attributes.get("leave").contains(leaves("meeting-42")))
      }
      .take(200)
      .collectFirst { case Some(span) => span }
      .getOrElse(fail("the request was not traced"))
  Then("the trace of the request names the acting service {string} of {string}") {
    (service: String, project: String) =>
      assertEquals(traced.attributes.get("acting"), Some(s"$project/$service"))
      assertEquals(traced.subject, Some("ada"))
  }
  Then("the trace names the leave")(() =>
    assertEquals(traced.attributes.get("leave"), Some(leaves("meeting-42")))
  )

  // ── changing.feature's scenario of a method, a socket and a tool ──────────

  test(
    "a leave that allows changes opens a gRPC method marked as changing for a person, and no socket and no MCP tool"
  ) {
    told.clear()
    val own                = issuer.token("ada")
    val (socket, tools, _) = presented(own)
    assert(socket.isRight && tools._1 == 200, s"$socket $tools")
    assertEquals(handlers.size, 5, "the person's own token opens each")
    told.clear()

    val here  = kit.serviceRef
    val terms = LeaveWire.Terms(
      reference = "meeting-42",
      allows = "change",
      services = Some(Vector(LeaveWire.Service(here.project, here.name)))
    )
    leaves += "meeting-42" -> desk.desk.give(ask(terms), "ada", Some(issuer.issuer)).id
    val (refusedSocket, tool, methods) = presented(take())
    assertEquals(methods("Confirm"), Status.OK)
    val unmarked = methods("Place")
    assertEquals(unmarked.getCode, Status.Code.PERMISSION_DENIED)
    assert(unmarked.getDescription.contains("not marked as changing for a person"), unmarked)
    assert(refusedSocket.isLeft, refusedSocket.toString)
    assertEquals(tool._1, 403, tool.toString)
    // It reads at a service it names, by the method marked as only reading.
    assertEquals(handlers.map(_.route).toSet, Set("Find", "Confirm"))
    assertEquals(handlers.flatMap(_.principal).map(_.subject).distinct, Vector("ada"))
  }
