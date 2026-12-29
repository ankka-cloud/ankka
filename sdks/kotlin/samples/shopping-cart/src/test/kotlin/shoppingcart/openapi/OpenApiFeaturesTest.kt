package shoppingcart.openapi

import com.fasterxml.jackson.databind.JsonNode
import io.cucumber.java.AfterAll
import io.cucumber.java.Before
import io.cucumber.java.en.Given
import io.cucumber.java.en.Then
import io.cucumber.java.en.When
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.platform.suite.api.ConfigurationParameter
import org.junit.platform.suite.api.IncludeEngines
import org.junit.platform.suite.api.SelectFile
import org.junit.platform.suite.api.Suite

/**
 * `features/openapi-documents/languages.feature` (feature 067) and the outlines of `marks.feature`
 * (feature 073): their Kotlin rows, against the cart written in Kotlin and a route marked in it. Its document is written by its own `main`, as `ankka openapi` writes it, and
 * compared with the Scala cart's kept document. The Scala and Java rows are skipped here and run by
 * `OpenApiJavaFeatures`; the rows of languages with no document yet are `OpenApiCommandSuite`'s.
 */
@Suite
@IncludeEngines("cucumber")
@SelectFile("../../../../features/openapi-documents/languages.feature")
@SelectFile("../../../../features/openapi-documents/marks.feature")
@ConfigurationParameter(key = "cucumber.glue", value = "shoppingcart.openapi")
@ConfigurationParameter(key = "cucumber.filter.name", value = OpenApiFeaturesTest.SCENARIOS)
@ConfigurationParameter(key = "cucumber.publish.quiet", value = "true")
class OpenApiFeaturesTest {
    companion object {
        /** The scenarios that have a Kotlin row, by name. */
        const val SCENARIOS =
            "^(the same service has the same document in every language that has one" +
                "|a route description says the same in every language that has one" +
                "|a route's marks are in the document in every language that has one" +
                "|a route marked as changing for a person says so in the document in every language that has one)$"
    }
}

class OpenApiSteps {
    private lateinit var scenario: String
    private var language = ""
    private var main = "shoppingcart.kotlin.MainKt"
    private var service = "cart"
    private lateinit var document: JsonNode

    @Before
    fun named(scenario: io.cucumber.java.Scenario) {
        this.scenario = scenario.name
    }

    @Given("a service {string} with an HTTP endpoint for the path {string}")
    fun serviceWithEndpoint(service: String, path: String) {
        assertEquals("players" to "/players", service to path)
        this.service = service
    }

    @Given("the route {string} is marked as only reading and as answering for its caller")
    fun markedRoute(route: String) {
        assertEquals("POST /players/me/search", route)
        main = "shoppingcart.openapi.MarkedPlayersKt"
    }

    @Given("the route {string} is marked as changing for a person")
    fun changingRoute(route: String) {
        assertEquals("POST /players/{playerId}/ban", route)
        main = "shoppingcart.openapi.MarkedPlayersKt"
    }

    @Then("the document says that the route {string} changes for a person")
    fun changesForPerson(route: String) {
        val op = WrittenDocument.operations(document, "/players").getValue(route)
        assertTrue(op.path("x-ankka-changes-for-person").asBoolean(false), "$op")
    }

    @Given("the service {string} is written in {string}")
    fun writtenIn(service: String, written: String) {
        assertEquals(this.service, service)
        assumeTrue(written == "kotlin", "the $written row is run by OpenApiJavaFeatures")
        language = written
        kotlinRows += scenario
    }

    @Given("the route {string} has a route description naming the refusal {string} and the query parameter {string}")
    fun describedRoute(route: String, refusal: String, query: String) {
        assertEquals("GET /carts/{cartId}", route)
        assertEquals("not found" to "currency", refusal to query)
        main = "shoppingcart.openapi.DescribedCartKt"
    }

    @When("the developer writes the service's OpenAPI document")
    fun writes() {
        assertEquals("kotlin", language)
        document = WrittenDocument.parse(WrittenDocument.of(main))
    }

    @Then("the document holds the same routes, path parameters, answers and shapes as the service written in {string}")
    fun sameAs(other: String) {
        assertEquals("scala", other)
        val scala = WrittenDocument.parse(Files.readAllBytes(Path.of("../../../../samples/shopping-cart/openapi.json")))
        val expected = WrittenDocument.operations(scala, "/carts")
        val found = WrittenDocument.operations(document, "/carts")
        assertTrue(expected.isNotEmpty(), "the Scala cart's document holds no route under /carts")
        assertEquals(expected.keys, found.keys, "the routes")
        val differences = expected.toSortedMap().flatMap { (route, op) ->
            WrittenDocument.differences(route, op, scala, found.getValue(route), document)
        }
        assertTrue(differences.isEmpty(), differences.joinToString("\n"))
    }

    @Then("the document says that the route {string} only reads and answers for its caller")
    fun marks(route: String) {
        val op = WrittenDocument.operations(document, "/players").getValue(route)
        assertTrue(op.path("x-ankka-reads").asBoolean(false), "$op")
        assertTrue(op.path("x-ankka-answers-for-caller").asBoolean(false), "$op")
    }

    @Then("the route has the refusal {string} and the query parameter {string}")
    fun refusalAndQuery(refusal: String, query: String) {
        val op = document.path("paths").path("/carts/{cartId}").path("get")
        val reasons = op.path("responses").properties().map { it.value.path("description").asText() }
        assertTrue(refusal in reasons, "$reasons")
        val queries = op.path("parameters").filter { it.path("in").asText() == "query" }.map { it.path("name").asText() }
        assertTrue(query in queries, "$queries")
    }
}

/** The scenario of every Kotlin row that ran: a row skipped or filtered out would look like a pass. */
private val kotlinRows = ConcurrentLinkedQueue<String>()

// Top-level, so it is a plain static method: cucumber refuses a companion object's.
@AfterAll
fun everyKotlinRowRan() {
    assertEquals(4, kotlinRows.size, "Kotlin rows run: $kotlinRows")
}
