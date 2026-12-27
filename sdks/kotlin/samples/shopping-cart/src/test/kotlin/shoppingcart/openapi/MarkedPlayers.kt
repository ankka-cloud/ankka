package shoppingcart.openapi

import ankka.javasdk.Ankka
import ankka.javasdk.http.Acl
import ankka.javasdk.http.HttpEndpoint
import ankka.javasdk.spi.RouteRegistrar
import ankka.kotlin.dsl.routes

/** Routes marked in Kotlin's own form, for features/openapi-documents/marks.feature. */
class MarkedPlayersEndpoint : HttpEndpoint(), RouteRegistrar {
    override fun acl(): Acl = Acl.allowAll()

    override fun routes() = routes {
        described({ answersForCaller() }) {
            onlyReading { post("/players/me/search") { "found" } }
        }
        changingForPerson { post("/players/{playerId}/ban") { "banned ${path("playerId")}" } }
    }
}

/** A service of those routes, started as a service's `main` starts it. */
fun main() {
    Ankka.service("players").withEndpoint(MarkedPlayersEndpoint::class.java).start()
        .whenTerminated().toCompletableFuture().join()
}
