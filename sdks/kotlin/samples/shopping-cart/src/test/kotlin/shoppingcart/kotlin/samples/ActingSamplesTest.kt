package shoppingcart.kotlin.samples

import ankka.http.Acl as ScalaAcl
import ankka.http.AuthDecision
import ankka.http.RequestContext
import ankka.http.TokenAuthenticator
import ankka.javasdk.Ankka
import ankka.javasdk.bridge.Acls
import ankka.javasdk.client.ServiceResponse
import ankka.javasdk.http.Acl
import ankka.javasdk.leaves.ServiceRef
import ankka.javasdk.testkit.AnkkaTestKit
import ankka.javasdk.testkit.Settings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import scala.collection.immutable.Vector
import scala.collection.immutable.`Vector$`

/** Admits whoever the test kit names, and nobody else: where a service would write `Acl.oidc()`. */
private object NobodysTokens : TokenAuthenticator {
    val rule: Acl = Acls.fromScala(ScalaAcl.`Authenticate$`.`MODULE$`.apply(this))

    override fun authorizationServers(): Vector<String> = `Vector$`.`MODULE$`.empty()

    override fun apply(context: RequestContext): AuthDecision =
        AuthDecision.`Unauthenticated$`.`MODULE$`.apply("realm=\"orders\"")
}

/** The documentation's Kotlin samples of acting for a person (feature 073), run in the kit. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ActingSamplesTest {
    private lateinit var kit: AnkkaTestKit

    @BeforeAll
    fun start() {
        CustomerOrdersEndpoint.rule = { NobodysTokens.rule }
        kit = AnkkaTestKit.start(
            Ankka.service("assistant")
                .withEndpoint(CustomerOrdersEndpoint::class.java)
                .withEndpoint(AssistantEndpoint::class.java),
            Settings.defaults().withScriptedService("orders"),
        )
    }

    @AfterAll
    fun stop() = kit.close()

    // docs:start acting-kit
    /** The person may do both; the service acting for them may only read. */
    @Test
    fun `a person places an order, and a service acting for them only reads`() {
        val ada = mapOf(kit.asPerson("ada").toPair())
        val assistant = mapOf(kit.asActing("ada", "support", "assistant", "chat-7").toPair())

        val read = kit.get("/customer/orders", assistant)
        assertEquals("the orders of ada, read by support/assistant for chat-7", read.body)
        assertEquals(200, kit.send("POST", "/customer/orders", headers = ada).status)
        assertEquals(403, kit.send("POST", "/customer/orders", headers = assistant).status)
    }

    /** The service asks, the test answers for the person, and the service has its leave. */
    private fun givenLeave(): String {
        val ada = mapOf(kit.asPerson("ada").toPair())
        kit.send("POST", "/assistant/chat-7/leave", headers = ada)
        val asked = kit.leaves().next()
        kit.leaves().give(asked.code, "ada")
        assertEquals("given", kit.get("/assistant/leaves/${asked.code}", ada).body)
        return asked.code
    }
    // docs:end acting-kit

    // docs:start acting-change-test
    /** A leave that allows changes places an order where it names this service, and nowhere else. */
    @Test
    fun `a leave that allows changes places an order where it names this service`() {
        val here = listOf(kit.serviceRef())
        val assistant = kit.asActing("ada", "support", "assistant", "chat-7", here).toPair()
        val placed = kit.send("POST", "/customer/orders", headers = mapOf(assistant))
        assertEquals("placed for ada", placed.body)

        val elsewhere = listOf(ServiceRef("shop", "billing"))
        val other = kit.asActing("ada", "support", "assistant", "chat-7", elsewhere).toPair()
        val refused = kit.send("POST", "/customer/orders", headers = mapOf(other))
        assertEquals(403, refused.status)
        assertTrue(refused.body.contains("the leave does not name this service"), refused.body)
    }
    // docs:end acting-change-test

    @Test
    fun `a leave that allows changes is asked for, given and used at the service it names`() {
        val orders = kit.service("orders")
        orders.answer { ServiceResponse(200, "text/plain", "placed for ada".toByteArray(), listOf()) }
        val before = orders.requests().size
        val ada = mapOf(kit.asPerson("ada").toPair())
        val code = kit.send("POST", "/assistant/chat-8/leave/orders", headers = ada).body
        val asked = kit.leaves().next()
        assertEquals("change", asked.allows)
        assertEquals(listOf(ServiceRef("shop", "orders")), asked.services)
        kit.leaves().give(code, "ada")
        assertEquals("placed for ada", kit.send("POST", "/assistant/orders/$code/place", headers = ada).body)
        assertEquals("POST", orders.requests()[before].method)
        assertEquals("orders: 0 made, 0 refused", kit.get("/assistant/orders/$code/changes", ada).body)
        orders.answer { ServiceResponse(404, "text/plain", "sold out".toByteArray(), listOf()) }
        val unplaced = kit.send("POST", "/assistant/orders/$code/place", headers = ada)
        assertEquals(404, unplaced.status)
        assertTrue(unplaced.body.contains("sold out"), unplaced.body)
    }

    @Test
    fun `the marks open a search to a read-only leave, and close the addresses to it`() {
        val ada = mapOf(kit.asPerson("ada").toPair())
        val assistant = mapOf(kit.asActing("ada", "support", "assistant", "chat-7").toPair())
        assertEquals("the orders of ada", kit.get("/customer/orders", ada).body)
        assertEquals(200, kit.send("POST", "/customer/orders/search", "\"tea\"", assistant).status)
        assertEquals(403, kit.get("/customer/addresses", assistant).status)
        assertEquals(200, kit.get("/customer/addresses", ada).status)
    }

    @Test
    fun `a leave is asked for, given, used and ended`() {
        val orders = kit.service("orders")
        orders.answer { ServiceResponse(200, "text/plain", "two".toByteArray(), listOf()) }
        val code = givenLeave()
        val ada = mapOf(kit.asPerson("ada").toPair())
        // Another person who learned the code reads nothing of hers, and ends nothing.
        val bob = mapOf(kit.asPerson("bob").toPair())
        assertEquals(403, kit.get("/assistant/orders/$code", bob).status)
        assertEquals(403, kit.send("POST", "/assistant/leaves/$code/end", headers = bob).status)
        assertEquals(0, orders.requests().size)
        assertEquals("two", kit.get("/assistant/orders/$code", ada).body)
        assertTrue(orders.requests()[0].headers.toString().contains("Bearer "), "${orders.requests()}")
        assertEquals(204, kit.send("POST", "/assistant/leaves/$code/end", headers = ada).status)
        val refused = kit.get("/assistant/orders/$code", ada).body
        assertTrue(refused.contains("the leave was ended by the service"), refused)
    }
}
