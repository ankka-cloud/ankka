package shoppingcart.kotlin.samples

import ankka.javasdk.Done
import ankka.javasdk.annotations.Get
import ankka.javasdk.annotations.Post
import ankka.javasdk.http.Acl
import ankka.javasdk.http.HttpEndpoint
import ankka.javasdk.http.Problem
import ankka.javasdk.http.ProblemException
import ankka.javasdk.leaves.LeaveOutcome
import ankka.javasdk.leaves.LeaveRefused
import ankka.javasdk.leaves.LeaveTerms
import ankka.javasdk.spi.RouteRegistrar
import ankka.kotlin.actingOrNull
import ankka.kotlin.dsl.routes
import ankka.kotlin.orNull
import java.time.Duration

data class FoundOrders(val orders: List<String>)

data class Address(val line: String)

/** A signed-in customer's orders, read by them or by a service acting for them. */
class CustomerOrdersEndpoint : HttpEndpoint(), RouteRegistrar {

    override fun acl(): Acl = rule()

    // docs:start acting-service
    /** The principal is the person either way; `acting` is the service that asked for them. */
    @Get("/customer/orders")
    fun orders(): String {
        val person = checkNotNull(principal().orNull())
        val service = person.actingOrNull ?: return "the orders of ${person.subject}"
        return "the orders of ${person.subject}, read by ${service.project}/${service.service} for ${service.reference}"
    }
    // docs:end acting-service

    // docs:start acting-marks
    override fun routes() = routes {
        // A search that is a POST: it changes nothing, so a read-only leave opens it.
        onlyReading {
            described({ answersForCaller(); answers<FoundOrders>() }) {
                post<String>("/customer/orders/search") { text ->
                    FoundOrders(listOf("${request.principal().get().subject}'s order of $text"))
                }
            }
        }
        // Answered to the person's own token, and to no service acting for them.
        refusingActingServices {
            get("/customer/addresses") { Address("1 Analytical Row") }
        }
    }
    // docs:end acting-marks

    /** Neither mark, and not a GET: a read-only leave does not open it. */
    @Post("/customer/orders")
    fun place(): String = "placed"

    companion object {
        /** The issuers the service's environment lists; a test holds a rule of its own here. */
        var rule: () -> Acl = Acl::oidc
    }
}

// docs:start acting-leaves
/** An assistant that reads a customer's orders for them, once they give it leave to. */
class AssistantEndpoint : HttpEndpoint() {

    /** Only somebody signed in asks: what is read for a person is answered to that person. */
    override fun acl(): Acl = CustomerOrdersEndpoint.rule()

    /** Asks for a leave for one conversation, and answers the code to show the person. */
    @Post("/assistant/{conversation}/leave")
    fun ask(conversation: String): String =
        leaves().ask(LeaveTerms.of(conversation).withLasts(Duration.ofHours(1))).code

    /** What became of it. Once given, the outcome names the leave and the person it is from. */
    @Get("/assistant/leaves/{code}")
    fun outcome(code: String): String =
        when (leaves().outcome(code)) {
            is LeaveOutcome.Given -> "given"
            is LeaveOutcome.Open -> "not answered yet"
            is LeaveOutcome.Declined -> "declined"
            is LeaveOutcome.Lapsed -> "nobody answered in time"
        }

    /** The leave given under a code, to the person who gave it and to nobody else. */
    private fun givenByCaller(code: String): String {
        val given = leaves().outcome(code) as? LeaveOutcome.Given
        if (given == null || given.person.subject != principal().orNull()?.subject) {
            throw ProblemException(Problem.forbidden("you gave no leave under this code"))
        }
        return given.leave
    }

    /** Reads the person's orders from another service, as the person. */
    @Get("/assistant/orders/{code}")
    fun orders(code: String): String {
        val leave = givenByCaller(code)
        return try {
            leaves().acting(leave).service("orders").getText("/customer/orders")
        } catch (refused: LeaveRefused) {
            throw ProblemException(refused.problem()) // the person ended it, say
        }
    }

    /** Ends the leave when the conversation is over. */
    @Post("/assistant/leaves/{code}/end")
    fun end(code: String): Done {
        leaves().end(givenByCaller(code))
        return Done.DONE
    }
}
// docs:end acting-leaves
