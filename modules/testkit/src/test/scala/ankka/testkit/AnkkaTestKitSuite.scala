package ankka.testkit

import ankka.http.*
import ankka.sdk.ServiceRef

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}

/**
 * A request a test sends as a person, or as a service acting for one (feature 073), with no issuer
 * and no cluster: answered at an authenticated route as it would be with a token.
 */
class AnkkaTestKitSuite extends munit.FunSuite with LogCapturing:

  /** Verifies nobody: whoever gets in was named by the test. */
  private object NobodysTokens extends TokenAuthenticator:
    def authorizationServers: Vector[String]         = Vector.empty
    def apply(context: RequestContext): AuthDecision =
      AuthDecision.Unauthenticated("""realm="orders"""")

  private final class Orders extends HttpEndpoint("/orders"):
    val acl: Acl = Acl.Authenticate(NobodysTokens)
    get("/")(() =>
      val acting = principal.acting.fold("nobody")(a => s"${a.project}/${a.service} ${a.reference}")
      s"${principal.subject} ${principal.issuer.getOrElse("-")} ${principal.roles.mkString(",")} by $acting"
    )
    post("/")(() => "placed")
    changingForPerson {
      post("/confirm")(() => s"confirmed ${principal.acting.exists(_.allowsChanges)}")
    }
    withAcl(Acl.Authenticate(_ => AuthDecision.Unauthenticated("""realm="keys""""))) {
      get("/keyed")(() => "never")
    }

  /** Admits a token under a leave as `Oidc` does, by what the server verified of it. */
  private object Leaves extends TokenAuthenticator:
    def authorizationServers: Vector[String]         = Vector.empty
    def apply(context: RequestContext): AuthDecision = context.leave match
      case Some(leave) =>
        AuthDecision.Allow(
          Principal(leave.subject, issuer = Some(leave.issuer), acting = Some(leave.acting))
        )
      case None => AuthDecision.Unauthenticated("""realm="smith"""")

  /** Asks for a leave when told to, as a service that acts for people does. */
  private final class Smith(clients: EndpointClients) extends HttpEndpoint("/smith"):
    val acl: Acl = Acl.AllowAll
    post("/ask/{reference}")((reference: String) =>
      clients.leaves.ask(ankka.sdk.LeaveTerms(reference)).code
    )
    post("/token/{leave}")((leave: String) => clients.leaves.token(leave).value)
    withAcl(Acl.Authenticate(Leaves)) {
      get("/me")(() => s"${principal.subject} ${principal.acting.map(_.reference)}")
    }

  private var testKit: AnkkaTestKit = null

  override def beforeAll(): Unit =
    testKit = AnkkaTestKit.start(Nil, Seq(HttpServer.at("127.0.0.1", 0)(_ => Orders(), Smith(_))))

  override def afterAll(): Unit = if testKit != null then testKit.stop()

  private def send(method: String, path: String, header: Option[(String, String)]): (Int, String) =
    val base    = testKit.service.boundAddresses.find(_.startsWith("http")).get
    val request = HttpRequest
      .newBuilder(URI.create(base + path))
      .method(method, HttpRequest.BodyPublishers.noBody())
    header.foreach((k, v) => request.header(k, v))
    val response =
      HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString())
    (response.statusCode, response.body)

  // features/leaves/local.feature, the scenarios the Scala test kit holds, each by its name.

  test("the test kit calls a route as a person") {
    assertEquals(
      send("GET", "/orders/", Some(testKit.asPerson("ada", roles = Set("buyer")))),
      (200, "ada ankka buyer by nobody")
    )
    assertEquals(send("POST", "/orders/", Some(testKit.asPerson("ada")))._1, 200)
    assertEquals(send("GET", "/orders/", None)._1, 401)
  }

  test(
    "the test kit calls a route as a service acting for a person under a read-only leave, and " +
      "the test kit is a person and an acting service in every language (Scala)"
  ) {
    val smith = testKit.asActing("ada", "meetings", "smith", "meeting-42")
    assertEquals(
      send("GET", "/orders/", Some(smith)),
      (200, "ada ankka  by meetings/smith meeting-42")
    )
    val (status, body) = send("POST", "/orders/", Some(smith))
    assertEquals(status, 403)
    assert(body.contains("the leave is read only"), body)
  }

  test(
    "the test kit calls a route as a service acting for a person under a leave that allows " +
      "changes at the service under test, and the test kit is an acting service under a leave " +
      "that allows changes in every language (Scala)"
  ) {
    def smith(at: ServiceRef*) =
      Some(testKit.asActing("ada", "meetings", "smith", "meeting-42", changesAt = at))
    assertEquals(testKit.serviceRef, ServiceRef("local", "ankka-test"))
    val named = smith(ServiceRef("shop", "stock"), testKit.serviceRef)
    assertEquals(send("POST", "/orders/confirm", named), (200, "confirmed true"))
    val (unmarked, why) = send("POST", "/orders/", named)
    assertEquals(unmarked, 403)
    assert(why.contains("this route is not marked as changing for a person"), why)
    assertEquals(
      send("POST", "/orders/confirm", Some(testKit.asActing("ada", "m", "smith", "r")))._1,
      403,
      "a read-only leave"
    )
  }

  test(
    "the test kit calls a route under a leave that allows changes and does not name the service " +
      "under test, and is refused"
  ) {
    val smith = testKit.asActing(
      "ada",
      "meetings",
      "smith",
      "meeting-42",
      changesAt = Seq(ServiceRef("shop", "stock"))
    )
    val (away, unnamed) = send("POST", "/orders/confirm", Some(smith))
    assertEquals(away, 403)
    assert(unnamed.contains("the leave does not name this service"), unnamed)
  }

  test("the test kit gives, declines and ends the leaves the service under test asks for") {
    val code  = send("POST", "/smith/ask/meeting-42", None)._2
    val asked = testKit.leaves.next()
    assertEquals((asked.code, asked.reference), (code, "meeting-42"))
    val leave = testKit.leaves.give(code, person = "ada")
    val token = send("POST", s"/smith/token/$leave", None)._2
    assertEquals(
      send("GET", "/smith/me", Some("Authorization" -> s"Bearer $token")),
      (200, "ada Some(meeting-42)")
    )
    testKit.leaves.end(leave)
    assertEquals(testKit.leaves.standing, Vector.empty)
    assertEquals(send("GET", "/smith/me", None)._1, 401)

    val second = send("POST", "/smith/ask/meeting-43", None)._2
    assertEquals(testKit.leaves.next().code, second)
    testKit.leaves.decline(second)
    assertEquals(
      testKit.service.services.leaves.outcome(second),
      ankka.sdk.LeaveOutcome.Declined
    )

    // Ended before the service took a token, so none is kept for it to hand out.
    val third = testKit.leaves.give(send("POST", "/smith/ask/meeting-44", None)._2, "ada")
    testKit.leaves.end(third)
    val refused =
      intercept[ankka.sdk.LeaveRefused](testKit.service.services.leaves.token(third))
    assert(refused.getMessage.contains("ended by the person"), refused.getMessage)
  }

  test("a named person opens nothing on a route that admits another credential") {
    assertEquals(send("GET", "/orders/keyed", Some(testKit.asPerson("ada")))._1, 401)
  }
