package ankka.kotlin.dsl

import ankka.http.Acl as ScalaAcl
import ankka.http.AuthDecision
import ankka.http.RequestContext
import ankka.http.TokenAuthenticator
import ankka.javasdk.Ankka
import ankka.javasdk.annotations.ChangesForPerson
import ankka.javasdk.annotations.Command
import ankka.javasdk.annotations.ComponentId
import ankka.javasdk.annotations.Get
import ankka.javasdk.annotations.OnlyReads
import ankka.javasdk.annotations.Post
import ankka.javasdk.annotations.RefusesActingServices
import ankka.javasdk.bridge.Acls
import ankka.javasdk.component.EventSourcedEntity
import ankka.javasdk.effect.Effect
import ankka.javasdk.http.Acl
import ankka.javasdk.http.HttpEndpoint
import ankka.javasdk.leaves.ServiceRef
import ankka.javasdk.spi.RouteRegistrar
import ankka.javasdk.testkit.AnkkaTestKit
import ankka.kotlin.actingOrNull
import ankka.kotlin.attributionOrNull
import ankka.kotlin.orNull
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import scala.collection.immutable.Vector
import scala.collection.immutable.`Vector$`

/** Admits whoever the test kit names, and nobody else: where a service would write `Acl.oidc()`. */
internal object NobodysTokens : TokenAuthenticator {
    val rule: Acl = Acls.fromScala(ScalaAcl.`Authenticate$`.`MODULE$`.apply(this))

    override fun authorizationServers(): Vector<String> = `Vector$`.`MODULE$`.empty()

    override fun apply(context: RequestContext): AuthDecision =
        AuthDecision.`Unauthenticated$`.`MODULE$`.apply("realm=\"orders\"")
}

data class Viewings(val by: List<String> = emptyList())

data class Viewed(val n: Int)

/** Who viewed an order, and what acted for them, as the event's context says. */
@ComponentId("kotlin-viewings")
class ViewedOrder : EventSourcedEntity<Viewings, Viewed>() {
    override fun emptyState() = Viewings()

    override fun applyEvent(state: Viewings, event: Viewed): Viewings {
        val who = eventContext().attributionOrNull + (eventContext().actingOrNull?.let { " for ${it.reference}" } ?: "")
        return Viewings(state.by + who)
    }

    @Command("view")
    fun view(): Effect<Viewings> {
        // The command's context names what the event's will.
        val acting = context().actingOrNull?.service
        return effects().persist(Viewed(currentState().by.size)).thenReply { Viewings(it.by + "by $acting") }
    }
}

/** Marked by annotation, and in Kotlin's own form. */
class MarkedOrders : HttpEndpoint(), RouteRegistrar {
    override fun acl(): Acl = NobodysTokens.rule

    @Get("/orders/whose")
    fun whose(): String {
        val person = checkNotNull(principal().orNull())
        return person.subject + (person.actingOrNull?.let { " for ${it.reference}" } ?: "")
    }

    @Post("/orders/{id}/viewed")
    @OnlyReads
    fun viewed(id: String): Viewings = componentClient().forEventSourcedEntity(id).call(ViewedOrder::view).invoke()

    @Get("/orders/mine")
    @RefusesActingServices
    fun mine(): String = "mine"

    @Post("/orders/{id}/change")
    @ChangesForPerson
    fun change(id: String): String =
        id + (principal().orNull()?.actingOrNull?.let { " ${it.allowsChanges()} at ${it.services}" } ?: " hers")

    override fun routes() = routes {
        changingForPerson { post("/coded/change") { "changed" } }
        onlyReading {
            post("/coded/search") { "found" }
            refusingActingServices { post("/coded/both") { "both" } }
            post("/coded/again") { "again" }
        }
        refusingActingServices { get("/coded/mine") { "mine" } }
        post("/coded/plain") { "placed" }
        get("/coded/read") { "read" }
    }
}

/** A person and a service acting for one, at routes marked each way (feature 073). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ActingTest {
    private lateinit var kit: AnkkaTestKit

    @BeforeAll
    fun start() {
        kit = AnkkaTestKit.start(
            Ankka.service("orders").register(ViewedOrder::class.java).withEndpoint(MarkedOrders::class.java)
        )
    }

    @AfterAll
    fun stop() = kit.close()

    private val ada get() = kit.asPerson("ada")
    private val smith get() = kit.asActing("ada", "meetings", "smith", "meeting-42")

    private fun send(method: String, path: String, person: Map.Entry<String, String>): Pair<Int, String> {
        val request = HttpRequest.newBuilder(kit.http().resolve(path))
            .method(method, HttpRequest.BodyPublishers.noBody())
            .header(person.key, person.value)
        val answer = kit.httpClient().send(request.build(), HttpResponse.BodyHandlers.ofString())
        return answer.statusCode() to answer.body()
    }

    private fun refused(why: String, answer: Pair<Int, String>) {
        assertEquals(403, answer.first, answer.second)
        assertTrue(answer.second.contains(why), answer.second)
    }

    @Test
    fun `the test kit is a person and an acting service in every language`() {
        assertEquals(200 to "ada", send("GET", "/orders/whose", ada))
        assertEquals(200 to "ada for meeting-42", send("GET", "/orders/whose", smith))
    }

    @Test
    fun `an entity's contexts name the person and the service that acted`() {
        assertEquals(200 to """{"by":["ada for meeting-42","by smith"]}""", send("POST", "/orders/o1/viewed", smith))
    }

    @Test
    fun `a leave that allows changes opens the routes marked for it, where it names this service`() {
        val here = kit.asActing("ada", "meetings", "smith", "meeting-42", listOf(kit.serviceRef()))
        assertEquals(200 to "o1 true at [${kit.serviceRef()}]", send("POST", "/orders/o1/change", here))
        assertEquals(200 to "o1 hers", send("POST", "/orders/o1/change", ada))
        assertEquals(200 to "changed", send("POST", "/coded/change", here))
        refused("not marked as changing for a person", send("POST", "/coded/plain", here))
        refused("the leave is read only", send("POST", "/coded/change", smith))
        val elsewhere = kit.asActing("ada", "meetings", "smith", "m", listOf(ServiceRef.of("shop", "core")))
        refused("the leave does not name this service", send("POST", "/coded/change", elsewhere))
        refused("the leave does not name this service", send("GET", "/coded/read", elsewhere))
    }

    @Test
    fun `a mark holds for the routes in its scope and no others`() {
        val readOnly = "the leave is read only"
        val refuses = "admits no service acting for a person"
        refused(refuses, send("GET", "/orders/mine", smith))
        assertEquals(200 to "mine", send("GET", "/orders/mine", ada))
        assertEquals(200 to "found", send("POST", "/coded/search", smith))
        refused(refuses, send("POST", "/coded/both", smith))
        assertEquals(200 to "both", send("POST", "/coded/both", ada))
        assertEquals(200 to "again", send("POST", "/coded/again", smith))
        refused(refuses, send("GET", "/coded/mine", smith))
        refused(readOnly, send("POST", "/coded/plain", smith))
        assertEquals(200 to "read", send("GET", "/coded/read", smith))
    }
}
