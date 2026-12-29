package ankka.javasdk.testkit

import ankka.http.{Acl, AuthDecision, RequestContext, TokenAuthenticator}
import ankka.javasdk.Ankka
import ankka.javasdk.bridge.Acls
import ankka.javasdk.client.ServiceResponse
import ankka.testkit.LogCapturing
import shoppingcart.javasdk.{ActingChecks, AssistantEndpoint, CustomerOrdersEndpoint}

import scala.concurrent.duration.DurationInt

/** The documentation's Java samples of acting for a person (feature 073), run in the Java kit. */
class ActingSamplesSuite extends munit.FunSuite with LogCapturing:

  override val munitTimeout = 3.minutes

  /** Stands where `Acl.oidc()` does, whose issuers the environment lists: it verifies nobody. */
  private object NobodysTokens extends TokenAuthenticator:
    def authorizationServers: Vector[String]         = Vector.empty
    def apply(context: RequestContext): AuthDecision =
      AuthDecision.Unauthenticated("""realm="orders"""")

  private var kit: AnkkaTestKit = null

  override def beforeAll(): Unit =
    ActingChecks.admitting(Acls.fromScala(Acl.Authenticate(NobodysTokens)))
    kit = AnkkaTestKit.start(
      Ankka
        .service("assistant")
        .withEndpoint(classOf[CustomerOrdersEndpoint])
        .withEndpoint(classOf[AssistantEndpoint]),
      Settings.defaults().withScriptedService("orders")
    )

  override def afterAll(): Unit = if kit != null then kit.close()

  test("the kit is a person, and a service acting for one") {
    ActingChecks.personAndActingService(kit)
  }

  test("the marks open a search to a read-only leave, and close the addresses to it") {
    val assistant = kit.asActing("ada", "support", "assistant", "chat-7")
    val ada       = kit.asPerson("ada")
    def status(method: String, path: String, as: java.util.Map.Entry[String, String]): Int =
      ActingChecks.send(kit, method, path, as).statusCode
    assertEquals(status("POST", "/customer/orders/search", assistant), 200)
    assertEquals(status("GET", "/customer/addresses", assistant), 403)
    assertEquals(status("GET", "/customer/addresses", ada), 200)
    assertEquals(
      ActingChecks.send(kit, "GET", "/customer/orders", ada).body,
      "the orders of ada"
    )
  }

  test("a leave is asked for, given, used and ended") {
    val orders = kit.service("orders")
    orders.answer(_ => ServiceResponse(200, "text/plain", "two".getBytes, java.util.List.of()))
    val code = ActingChecks.givenLeave(kit)
    val ada  = kit.asPerson("ada")
    def send(method: String, path: String, as: java.util.Map.Entry[String, String] = ada) =
      ActingChecks.send(kit, method, path, as)
    // Another person who learned the code reads nothing of hers, and ends nothing.
    val bob = kit.asPerson("bob")
    assertEquals(send("GET", s"/assistant/orders/$code", bob).statusCode, 403)
    assertEquals(send("POST", s"/assistant/leaves/$code/end", bob).statusCode, 403)
    assertEquals(orders.requests.size, 0)
    assertEquals(send("GET", s"/assistant/orders/$code").body, "two")
    assert(orders.requests.get(0).headers.toString.contains("Bearer "), orders.requests.toString)
    assertEquals(send("POST", s"/assistant/leaves/$code/end").statusCode, 204)
    val refused = send("GET", s"/assistant/orders/$code")
    assert(refused.body.contains("the leave was ended by the service"), refused.body)
  }

  test("a leave that allows changes places an order where it names this service") {
    ActingChecks.changingWhereNamed(kit)
  }

  test("a leave that allows changes is asked for, given and used at the service it names") {
    val orders = kit.service("orders")
    orders.answer(_ =>
      ServiceResponse(200, "text/plain", "placed for ada".getBytes, java.util.List.of())
    )
    val before                             = orders.requests.size
    val ada                                = kit.asPerson("ada")
    def send(method: String, path: String) = ActingChecks.send(kit, method, path, ada)
    val code                               = send("POST", "/assistant/chat-8/leave/orders").body
    val asked                              = kit.leaves().next()
    assertEquals(asked.allows, "change")
    assertEquals(
      asked.services,
      java.util.List.of(ankka.javasdk.leaves.ServiceRef("shop", "orders"))
    )
    kit.leaves().give(code, "ada")
    assertEquals(send("POST", s"/assistant/orders/$code/place").body, "placed for ada")
    val request = orders.requests.get(before)
    assertEquals((request.method, request.path), ("POST", "/customer/orders"))
    assertEquals(
      send("GET", s"/assistant/orders/$code/changes").body,
      "orders: 0 made, 0 refused"
    )
    orders.answer(_ => ServiceResponse(404, "text/plain", "sold out".getBytes, java.util.List.of()))
    val unplaced = send("POST", s"/assistant/orders/$code/place")
    assertEquals(unplaced.statusCode, 404)
    assert(unplaced.body.contains("sold out"), unplaced.body)
  }

  test("a token is printed without its value") {
    val token = ankka.javasdk.leaves.LeaveToken("secret", java.time.Instant.EPOCH)
    assertEquals(token.toString, "LeaveToken[value=***, expiresAt=1970-01-01T00:00:00Z]")
  }
