package ankka.javasdk.testkit.kinds

import ankka.http.{Acl as ScalaAcl, AuthDecision, RequestContext, TokenAuthenticator}
import ankka.javasdk.Ankka
import ankka.javasdk.bridge.TestAcls
import ankka.javasdk.client.ServiceResponse
import ankka.javasdk.problems.ServiceProblems
import ankka.javasdk.leaves.ServiceRef
import ankka.javasdk.testkit.kinds.broken.{ChangingTools, ReadingTools}
import ankka.javasdk.testkit.{AnkkaTestKit, Settings}
import ankka.testkit.LogCapturing
import io.grpc.stub.{ClientCalls, MetadataUtils}
import io.grpc.{
  CallOptions,
  ClientInterceptors,
  ManagedChannelBuilder,
  Metadata,
  MethodDescriptor,
  Status,
  StatusRuntimeException
}

import java.net.URI
import java.net.http.{HttpRequest, HttpResponse}
import java.time.Duration
import java.util.Map as JMap
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*

/**
 * Acting for a person in Java (feature 073): a person and a service acting for one, as the kit
 * names them, at routes and gRPC methods with each mark; and a service that asks for leaves, which
 * the test answers.
 */
class ActingSuite extends munit.FunSuite with LogCapturing:

  override val munitTimeout = 3.minutes

  /** Verifies nobody: whoever gets in was named by the test. */
  private object NobodysTokens extends TokenAuthenticator:
    def authorizationServers: Vector[String]         = Vector.empty
    def apply(context: RequestContext): AuthDecision =
      AuthDecision.Unauthenticated("""realm="orders"""")

  private var kit: AnkkaTestKit = null

  private type Header = JMap.Entry[String, String]

  override def beforeAll(): Unit =
    TestAcls.hold(ScalaAcl.Authenticate(NobodysTokens))
    kit = AnkkaTestKit.start(
      Ankka
        .service("acting")
        .register(classOf[Viewings])
        .register(classOf[Smith.Asking])
        .withEndpoint(classOf[Orders])
        .withEndpoint(classOf[Orders.Diary])
        .withEndpoint(classOf[Orders.Desk])
        .withEndpoint(classOf[Smith])
        .withGrpcEndpoint(classOf[MarkedGreeter]),
      Settings.defaults().withScriptedService("orders")
    )

  override def afterAll(): Unit = if kit != null then kit.close()

  private def send(
      method: String,
      path: String,
      header: Option[Header] = None,
      body: String = ""
  ): (Int, String) =
    val request = HttpRequest
      .newBuilder(URI.create(s"${kit.http()}$path"))
      .method(method, HttpRequest.BodyPublishers.ofString(body))
    header.foreach(h => request.header(h.getKey, h.getValue))
    val response = kit.httpClient().send(request.build(), HttpResponse.BodyHandlers.ofString())
    (response.statusCode, response.body)

  private lazy val ada: Option[Header] =
    Some(kit.asPerson("ada", java.util.Set.of("buyer"), JMap.of()))
  private lazy val smith: Option[Header] =
    Some(kit.asActing("ada", "meetings", "smith", "meeting-42"))

  private def refused(answer: (Int, String), why: String): Unit =
    assertEquals(answer._1, 403, answer.toString)
    assert(answer._2.contains(why), answer.toString)

  private val ReadOnly = "the leave is read only"
  private val Refuses  = "admits no service acting for a person"

  test("the test kit is a person and an acting service in every language") {
    assertEquals(send("GET", "/orders/whose", ada), (200, "ada [buyer]"))
    assertEquals(send("GET", "/orders/whose", smith), (200, "ada [] for meeting-42"))
    assertEquals(send("GET", "/orders/whose", Some(kit.asPerson("eve"))), (200, "eve []"))
    assertEquals(send("GET", "/orders/whose")._1, 401)
  }

  test("a read-only leave opens a GET and an @OnlyReads route, and no other") {
    refused(send("POST", "/orders", smith), ReadOnly)
    assertEquals(send("POST", "/orders", ada), (200, "placed"))
    assertEquals(send("POST", "/orders/search", smith), (200, "found"))
  }

  test("@RefusesActingServices admits the person alone, on a route or on a class's base") {
    refused(send("GET", "/orders/mine", smith), Refuses)
    assertEquals(send("GET", "/orders/mine", ada), (200, "mine"))
    refused(send("GET", "/diary", smith), Refuses)
    assertEquals(send("GET", "/diary", ada), (200, "dear diary"))
  }

  // ── A leave that allows changes (feature 074) ─────────────────────────────

  private def changing(at: ServiceRef*): Option[Header] =
    Some(kit.asActing("ada", "meetings", "smith", "meeting-42", at.asJava))

  test("a test names itself in a leave that allows changes, and only a marked route is opened") {
    val here = changing(kit.serviceRef())
    assertEquals(send("POST", "/orders/o1/change", here), (200, s"o1 true [${kit.serviceRef()}]"))
    assertEquals(send("POST", "/orders/o1/change", ada), (200, "o1 hers"))
    assertEquals(send("POST", "/coded/change", here), (200, "changed"))
    assertEquals(send("POST", "/desk", here), (200, "written"))
    refused(send("POST", "/orders", here), "not marked as changing for a person")
    refused(send("POST", "/coded/plain", here), "not marked as changing for a person")
    refused(send("POST", "/orders/o1/change", smith), ReadOnly)
  }

  test("a leave that names another service opens nothing here") {
    val elsewhere = changing(ServiceRef.of("shop", "core"))
    for (method, path) <- Vector("POST" -> "/orders/o1/change", "GET" -> "/orders/whose") do
      refused(send(method, path, elsewhere), "the leave does not name this service")
  }

  test("a route with marks that contradict each other stops the start") {
    val said = intercept[Throwable](
      AnkkaTestKit.start(Ankka.service("broken").withEndpoint(classOf[Orders.Contradicted])).close()
    )
    val words = Iterator.iterate(said)(_.getCause).takeWhile(_ != null).mkString("\n")
    assert(words.contains("marked as only reading and as changing for a person"), words)
  }

  test("a gRPC method marked as changing for a person is opened, and another is not") {
    val marked =
      AnkkaTestKit.start(Ankka.service("c").withGrpcEndpoint(classOf[MarkedGreeter.Changing]))
    try
      val here =
        marked.asActing("ada", "meetings", "smith", "m", java.util.List.of(marked.serviceRef()))
      assertEquals(grpc(marked, Greeter.HELLO, here), Right("changed"))
      denied(grpc(marked, Greeter.FIND, here), "not marked as changing for a person")
      denied(grpc(marked, Greeter.HELLO, smith.get), ReadOnly)
    finally marked.close()
  }

  test("a leave that allows changes is asked for, given, counted, declined and ended") {
    val code  = send("POST", "/smith/ask-changing", body = "meeting-50")._2
    val asked = LazyList.continually(kit.leaves().next()).find(_.code == code).get
    assertEquals((asked.allows, asked.services.toString), ("change", "[shop/core]"))
    val leave = kit.leaves().give(code, "ada")
    assertEquals(send("GET", s"/smith/outcome/$code")._2, s"$leave ada change [shop/core]")
    val counts = send("GET", s"/smith/changes/$leave")._2
    assertEquals(counts, "[ServiceChanges[service=shop/core, answered=0, refused=0]]")
    assertEquals(send("GET", s"/smith/plane/$leave")._1, 403)
    // Ended before a token was taken under it: one already held is good for its minute.
    val ended =
      kit.leaves().give(send("POST", "/smith/ask-changing", body = "meeting-52")._2, "ada")
    kit.leaves().end(ended)
    assert(!kit.leaves().standing.contains(ended))
    val (status, body) = send("GET", s"/smith/orders/$ended")
    assert(status >= 400 && body.contains("the leave was ended by the person"), s"$status $body")
    val other = send("POST", "/smith/ask-changing", body = "meeting-51")._2
    kit.leaves().decline(other)
    assertEquals(send("GET", s"/smith/outcome/$other"), (200, "declined"))
  }

  test("a wrong method is a 405 to whoever the path's route admits, and no other path is told of") {
    assertEquals(send("DELETE", "/orders/mine", ada)._1, 405)
    assertEquals(send("DELETE", "/orders/mine")._1, 401)
    assertEquals(send("GET", "/nowhere", ada)._1, 403)
  }

  test("a route declared in code is held to its marks") {
    assertEquals(send("POST", "/coded/search", smith), (200, "found"))
    refused(send("GET", "/coded/mine", smith), Refuses)
    refused(send("POST", "/coded/plain", smith), ReadOnly)
    assertEquals(send("GET", "/coded/mine", ada), (200, "mine"))
  }

  test("a command and its event name the person and the service that acted, on replay too") {
    val said = "ada by meetings/smith for meeting-42"
    assertEquals(send("POST", "/orders/o1/viewed", smith), (200, said))
    assertEquals(send("POST", "/orders/o1/viewed", ada), (200, "ada"))
    assertEquals(send("GET", "/orders/o1/viewings", ada), (200, s"""["$said","ada"]"""))
    kit.restartService()
    assertEquals(send("GET", "/orders/o1/viewings", ada), (200, s"""["$said","ada"]"""))
  }

  private def grpc(on: AnkkaTestKit, method: MethodDescriptor[String, String], as: Header) =
    val channel = ManagedChannelBuilder.forTarget(on.grpcAddress()).usePlaintext().build()
    val headers = Metadata()
    headers.put(Metadata.Key.of(as.getKey, Metadata.ASCII_STRING_MARSHALLER), as.getValue)
    try
      Right(
        ClientCalls.blockingUnaryCall(
          ClientInterceptors.intercept(channel, MetadataUtils.newAttachHeadersInterceptor(headers)),
          method,
          CallOptions.DEFAULT,
          "x"
        )
      )
    catch case e: StatusRuntimeException => Left(e.getStatus)
    finally channel.shutdownNow(): Unit

  private def denied(answer: Either[Status, String], why: String): Unit =
    val status = answer.left.getOrElse(fail(s"answered $answer"))
    assertEquals(status.getCode, Status.Code.PERMISSION_DENIED, status.toString)
    assert(status.getDescription.contains(why), status.toString)

  test("a gRPC method is held to its marks, and reads who acts") {
    assertEquals(grpc(kit, Greeter.HELLO, smith.get), Right("hello ada for meeting-42"))
    denied(grpc(kit, Greeter.FIND, smith.get), ReadOnly)
    assertEquals(grpc(kit, Greeter.FIND, ada.get), Right("found by ada"))
  }

  test("a gRPC method, or every one of a class, refuses acting services") {
    val refusing =
      AnkkaTestKit.start(Ankka.service("r").withGrpcEndpoint(classOf[MarkedGreeter.Refusing]))
    try
      denied(grpc(refusing, Greeter.HELLO, smith.get), Refuses)
      assertEquals(grpc(refusing, Greeter.HELLO, ada.get), Right("hello"))
      assertEquals(grpc(refusing, Greeter.FIND, smith.get), Right("found"))
    finally refusing.close()
    val alone =
      AnkkaTestKit.start(Ankka.service("a").withGrpcEndpoint(classOf[MarkedGreeter.Alone]))
    try
      denied(grpc(alone, Greeter.HELLO, smith.get), Refuses)
      assertEquals(grpc(alone, Greeter.HELLO, ada.get), Right("hello"))
    finally alone.close()
  }

  test("an MCP endpoint marked @OnlyReads is refused at start") {
    val problems = intercept[ServiceProblems](
      Ankka.service("broken").withMcpEndpoint(classOf[ReadingTools]).start()
    ).problems.asScala.map(_.toString).mkString("\n")
    assert(problems.contains("@OnlyReads"), problems)
  }

  test("an MCP endpoint marked @ChangesForPerson is refused at start") {
    val problems = intercept[ServiceProblems](
      Ankka.service("broken").withMcpEndpoint(classOf[ChangingTools]).start()
    ).problems.asScala.map(_.toString).mkString("\n")
    assert(problems.contains("@ChangesForPerson"), problems)
  }

  private def granted(reference: String): String =
    val (status, code) = send("POST", "/smith/ask", body = reference)
    assertEquals(status, 200, code)
    kit.leaves().give(code, "ada")

  test("a leave is asked for with its terms, answered by the test, and learned of") {
    val code  = send("POST", "/smith/ask", body = "meeting-42")._2
    val asked = kit.leaves().next()
    assertEquals((asked.code, asked.reference), (code, "meeting-42"))
    assertEquals(asked.organizations.get.asScala.toVector, Vector("acme"))
    assertEquals(send("GET", s"/smith/outcome/$code"), (200, "open"))
    val leave = kit.leaves().give(code, "ada")
    assertEquals(send("GET", s"/smith/outcome/$code"), (200, s"$leave ada"))
    assert(kit.leaves().standing.contains(leave))
    val other = send("POST", "/smith/ask", body = "meeting-43")._2
    kit.leaves().decline(other)
    assertEquals(send("GET", s"/smith/outcome/$other"), (200, "declined"))
  }

  test("a call under a leave carries its token and no other; an ended leave is refused") {
    val orders = kit.service("orders")
    orders.clear()
    orders.answer(_ => ServiceResponse(200, "text/plain", "theirs".getBytes, java.util.List.of()))
    val leave = granted("meeting-44")
    assertEquals(send("GET", s"/smith/orders/$leave"), (200, "theirs"))
    val headers = orders.requests.get(0).headers.asScala.map((k, v) => k.toLowerCase -> v)
    val token   = headers("authorization").stripPrefix("Bearer ")
    val said    = String(java.util.Base64.getUrlDecoder.decode(token.split('.')(1)), "UTF-8")
    assert(said.contains(""""sub":"ada"""") && said.contains(leave), said)
    assertEquals(headers.get("x-kept"), Some("yes"))
    assertEquals(send("GET", s"/smith/reads/$leave"), (200, "[]"))
    assert(send("GET", s"/smith/plane/$leave")._2.toInt >= 400)

    assertEquals(send("POST", s"/smith/end/$leave"), (200, "ended"))
    orders.clear()
    val (status, body) = send("GET", s"/smith/orders/$leave")
    assert(status >= 400 && status < 500, s"$status $body")
    assert(body.contains("the leave was ended by the service"), body)
    assert(orders.requests.isEmpty)
  }

  test("a workflow asks in a step, and is refused in a command handler") {
    assertEquals(send("POST", "/smith/workflow/w1"), (200, "asked"))
    kit.eventually(
      Duration.ofSeconds(20),
      () => assert(kit.leaves().next().reference == "in-a-step")
    )
    val (status, body) = send("POST", "/smith/workflow/w2/now")
    assertEquals(status, 400, body)
    assert(body.contains("in a step, not in a command handler"), body)
  }

  // Last: nothing answers a leave afterwards.
  test("a control plane that is out is a LeavesUnavailable") {
    kit.leaves().stop()
    val (status, body) = send("POST", "/smith/ask", body = "meeting-45")
    assertEquals(status, 503, body)
    assert(body.contains("the control plane did not answer"), body)
  }
