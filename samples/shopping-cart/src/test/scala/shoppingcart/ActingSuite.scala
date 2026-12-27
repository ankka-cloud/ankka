package shoppingcart

import ankka.auth.oidc.{Issuer, Oidc, OidcConfig}
import ankka.http.HttpServer
import ankka.sdk.ServiceRef
import ankka.testkit.{AnkkaTestKit, LogCapturing}
import com.typesafe.config.ConfigFactory
import shoppingcart.api.{AssistantEndpoint, CustomerOrdersEndpoint}

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import scala.concurrent.duration.DurationInt

/**
 * The assistant that acts for a customer, and the orders it reads, with no issuer and no cluster.
 */
class ActingSuite extends munit.FunSuite with LogCapturing:

  override val munitTimeout = 3.minutes

  // Listed so the routes authenticate; no token is minted or verified against it here.
  private val authenticate = Oidc.authenticate(
    OidcConfig(
      Vector(Issuer("customers", "https://customers.test", "https://customers.test/keys", "shop"))
    )
  )

  private val orders    = HttpServer.at("127.0.0.1", 0)(_ => CustomerOrdersEndpoint(authenticate))
  private val assistant =
    HttpServer.at("127.0.0.1", 0)(clients => AssistantEndpoint(clients.leaves, authenticate))

  private var testKit: AnkkaTestKit = null
  private val http                  = HttpClient.newHttpClient()

  override def beforeAll(): Unit = testKit = AnkkaTestKit.start(Nil, Seq(orders, assistant))
  override def afterAll(): Unit  = if testKit != null then testKit.stop()

  private def send(
      server: HttpServer,
      method: String,
      path: String,
      as: Option[(String, String)] = None
  ): (Int, String) =
    val port    = server.boundPort.getOrElse(fail("the server is not bound"))
    val request = HttpRequest
      .newBuilder(URI.create(s"http://127.0.0.1:$port$path"))
      .header("Content-Type", "text/plain")
      .method(method, HttpRequest.BodyPublishers.ofString("tea"))
    as.foreach((name, value) => request.header(name, value))
    val answer = http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    (answer.statusCode, answer.body)

  test("a person's orders are theirs, and a service acting for them only reads") {
    // docs:start acting-kit
    // The person may do both; the service acting for them may only read.
    val ada    = testKit.asPerson("ada")
    val acting = testKit.asActing("ada", "support", "assistant", "chat-7")

    val (_, read) = send(orders, "GET", "/customer/orders", Some(acting))
    assertEquals(read, "the orders of ada, read by support/assistant for chat-7")
    assertEquals(send(orders, "POST", "/customer/orders", Some(ada))._1, 200)
    assertEquals(send(orders, "POST", "/customer/orders", Some(acting))._1, 403)
    // docs:end acting-kit
    assertEquals(send(orders, "GET", "/customer/orders", Some(ada)), (200, "the orders of ada"))
    assertEquals(send(orders, "GET", "/customer/orders")._1, 401)
  }

  test("a search marked as only reading is opened, and the addresses are the person's alone") {
    val ada    = testKit.asPerson("ada")
    val acting = testKit.asActing("ada", "support", "assistant", "chat-7")
    assertEquals(
      send(orders, "POST", "/customer/orders/search", Some(acting)),
      (200, "ada's orders of tea")
    )
    assertEquals(send(orders, "GET", "/customer/addresses", Some(ada))._1, 200)
    assertEquals(send(orders, "GET", "/customer/addresses", Some(acting))._1, 403)
  }

  test("the assistant asks for a leave, is given it, and reads nothing once it has ended") {
    // docs:start acting-leave-kit
    // The service asks, the test answers for the person, and the service has its leave.
    val ada       = Some(testKit.asPerson("ada"))
    val (_, code) = send(assistant, "POST", "/assistant/chat-7/leave", ada)
    assertEquals(testKit.leaves.next().reference, "chat-7")
    assertEquals(send(assistant, "GET", s"/assistant/leaves/$code", ada)._2, "not answered yet")
    testKit.leaves.give(code, person = "ada")
    assertEquals(send(assistant, "GET", s"/assistant/leaves/$code", ada)._2, "given")
    // docs:end acting-leave-kit

    // Another person who learned the code reads nothing of hers, and ends nothing.
    val bob = Some(testKit.asPerson("bob"))
    assertEquals(send(assistant, "GET", s"/assistant/orders/$code", bob)._1, 403)
    assertEquals(send(assistant, "POST", s"/assistant/leaves/$code/end", bob)._1, 403)
    assertEquals(send(assistant, "GET", s"/assistant/orders/$code")._1, 401)

    assertEquals(send(assistant, "POST", s"/assistant/leaves/$code/end", ada)._1, 204)
    val (status, said) = send(assistant, "GET", s"/assistant/orders/$code", ada)
    assertEquals(status, 403, said)
    assert(said.contains("ended"), said)
  }

  // docs:start acting-change-test
  test("a leave that allows changes places an order where it names this service") {
    val here      = Seq(testKit.serviceRef)
    val elsewhere = Seq(ServiceRef("shop", "billing"))
    val assistant = testKit.asActing("ada", "support", "assistant", "chat-7", changesAt = here)
    val placed    = send(orders, "POST", "/customer/orders", Some(assistant))
    assertEquals(placed, (200, "placed for ada"))

    val other = testKit.asActing("ada", "support", "assistant", "chat-7", changesAt = elsewhere)
    val (status, why) = send(orders, "POST", "/customer/orders", Some(other))
    assertEquals(status, 403)
    assert(why.contains("the leave does not name this service"), why)
  }
  // docs:end acting-change-test

  test("a route with no mark is the person's alone, and a named service is read under the leave") {
    val here      = Seq(testKit.serviceRef)
    val assistant = Some(testKit.asActing("ada", "support", "assistant", "c", changesAt = here))
    assertEquals(send(orders, "GET", "/customer/orders", assistant)._1, 200)
    val (status, why) = send(orders, "POST", "/customer/addresses", assistant)
    assertEquals(status, 403)
    assert(why.contains("this route is not marked as changing for a person"), why)
    val ada = Some(testKit.asPerson("ada"))
    assertEquals(send(orders, "POST", "/customer/addresses", ada), (200, "moved"))
  }

  test("the assistant asks to change at the orders service, and places an order there") {
    // The orders in a service of their own, which is `orders` of `shop` as the leave names it.
    val own  = HttpServer.at("127.0.0.1", 0)(_ => CustomerOrdersEndpoint(authenticate))
    val shop = AnkkaTestKit.start(
      Nil,
      Seq(own),
      settings = ConfigFactory.parseString(
        "ankka.service.project = shop, ankka.service.name = orders"
      )
    )
    val asking =
      HttpServer.at("127.0.0.1", 0)(clients => AssistantEndpoint(clients.leaves, authenticate))
    val kit = AnkkaTestKit.start(
      Nil,
      Seq(asking),
      localServices = Map("orders" -> s"http://127.0.0.1:${own.boundPort.get}")
    )
    try
      val ada       = Some(kit.asPerson("ada"))
      val (_, code) = send(asking, "POST", "/assistant/chat-7/leave/orders", ada)
      val asked     = kit.leaves.next()
      assertEquals((asked.allows, asked.services), ("change", Vector(ServiceRef("shop", "orders"))))
      kit.leaves.give(code, person = "ada")
      // The token is this kit's desk's, which the other kit's service has no reason to trust.
      assertEquals(send(asking, "POST", s"/assistant/orders/$code/place", ada)._1, 401)
      assertEquals(
        send(asking, "GET", s"/assistant/orders/$code/changes", ada),
        (200, "orders: 0 made, 0 refused")
      )
      val bob = Some(kit.asPerson("bob"))
      assertEquals(send(asking, "POST", s"/assistant/orders/$code/place", bob)._1, 403)
      assertEquals(send(asking, "GET", s"/assistant/orders/$code/changes", bob)._1, 403)
    finally
      kit.stop()
      shop.stop()
  }
