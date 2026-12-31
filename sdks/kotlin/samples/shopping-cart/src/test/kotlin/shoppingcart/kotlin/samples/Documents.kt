package shoppingcart.kotlin.samples

import ankka.javasdk.Ankka
import ankka.javasdk.ServiceBuilder
import ankka.javasdk.annotations.EventShape
import ankka.javasdk.annotations.NeedsToken
import ankka.javasdk.annotations.Sse
import ankka.javasdk.codec.RecordCodec
import ankka.javasdk.http.Acl
import ankka.javasdk.http.AuthDecision
import ankka.javasdk.http.HttpEndpoint
import ankka.javasdk.http.Problem
import ankka.javasdk.http.ProblemException
import ankka.javasdk.http.SseEvent
import ankka.javasdk.spi.RouteRegistrar
import ankka.javasdk.testkit.AnkkaTestKit
import ankka.javasdk.testkit.Settings
import ankka.kotlin.dsl.routes
import ankka.kotlin.testkit.ankkaTestKit
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.stream.Stream

/** A greeting by name, described for the service's OpenAPI document; a name nobody has is refused. */
class GreetingsEndpoint : HttpEndpoint(), RouteRegistrar {
    override fun acl(): Acl = Acl.allowAll()

    override fun routes() = routes {
        described({ summary("A greeting for one name"); answers<String>(); refuses(404, "nobody has that name") }) {
            get("/greetings/{name}") {
                val name = path("name")
                if (name == "nobody") throw ProblemException(Problem.notFound("nobody"))
                "hello, $name"
            }
        }
    }
}

data class ParcelMoved(val parcelId: String, val place: String)

// docs:start headers-events
// The ACL is a function of the service's own, which the document cannot read; @NeedsToken says it.
@NeedsToken
class ParcelsEndpoint : HttpEndpoint(), RouteRegistrar {
    override fun acl(): Acl = Acl.authenticate { AuthDecision.unauthenticated("Bearer") }

    @Sse("/parcels/{parcelId}/events")
    @EventShape(ParcelMoved::class)
    fun events(parcelId: String): Stream<SseEvent> {
        val moved = RecordCodec.forType(ParcelMoved::class.java).toBytes(ParcelMoved(parcelId, "depot"))
        return Stream.of(SseEvent.named("moved", String(moved)))
    }

    override fun routes() = routes {
        described({ answers<String>(); header<String>("Idempotency-Key", required = true) }) {
            post("/parcels/{parcelId}/return") {
                val key = request.header("Idempotency-Key").orElseThrow {
                    ProblemException(Problem.badRequest("Idempotency-Key is required"))
                }
                "${path("parcelId")} is on its way back ($key)"
            }
        }
    }
}
// docs:end headers-events

// docs:start served
fun greetings(): ServiceBuilder =
    Ankka.service("greetings")
        .withEndpoint(GreetingsEndpoint::class.java)
        // GET /_ankka/openapi.json, answered to the callers this ACL admits.
        .withOpenApi(Acl.allowAll())
// docs:end served

private fun AnkkaTestKit.get(path: String): HttpResponse<String> =
    httpClient().send(HttpRequest.newBuilder(http().resolve(path)).GET().build(), HttpResponse.BodyHandlers.ofString())

/** The document of a service with the parcels endpoint. */
fun parcelsDocument(): String =
    ankkaTestKit(Ankka.service("parcels").withEndpoint(ParcelsEndpoint::class.java).withOpenApi(Acl.allowAll())) {
        get("/_ankka/openapi.json").body()
    }

/** The served document's body. */
fun servedDocument(): String = ankkaTestKit(greetings()) { get("/_ankka/openapi.json").body() }

// docs:start held
/** Two calls of a test, each answer checked against the service's document. */
fun heldToItsDocument() {
    // Closing fails, listing every answer the document does not allow.
    ankkaTestKit(greetings(), Settings.defaults().heldToDocument()) {
        get("/greetings/ada")
        get("/greetings/nobody") // 404, which the route's description names
    }
}
// docs:end held
