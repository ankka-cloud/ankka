package ankka.kotlin.reference

import ankka.javasdk.annotations.Body
import ankka.javasdk.annotations.ChangesForPerson
import ankka.javasdk.annotations.Get
import ankka.javasdk.annotations.OnlyReads
import ankka.javasdk.annotations.Post
import ankka.javasdk.annotations.RefusesActingServices
import ankka.javasdk.annotations.Socket
import ankka.javasdk.http.Acl
import ankka.javasdk.http.HttpEndpoint
import ankka.javasdk.http.Principal
import ankka.javasdk.http.Problem
import ankka.javasdk.http.ProblemException
import ankka.javasdk.http.WebSocket
import ankka.javasdk.leaves.LeaveOutcome
import ankka.javasdk.leaves.LeaveRefused
import ankka.javasdk.leaves.LeaveTerms
import ankka.javasdk.leaves.ServiceRef
import ankka.kotlin.actingOrNull
import ankka.kotlin.orNull
import ankka.kotlin.receiveOrNull

/** Admits only a verified token from the suite's test issuer, and says what its principal carried. */
class PrivateEndpoint : HttpEndpoint() {

    override fun acl(): Acl = KotlinReference.authenticated

    private fun who(): Principal = checkNotNull(principal().orNull()) { "no principal" }

    @Get("/private/")
    fun root(): String = "private"

    @Get("/private/me")
    fun me(): String {
        val p = who()
        return """{"subject":${quoted(p.subject)},"roles":${sortedArray(p.roles)},""" +
            """"tier":${quotedOrNull(p.claims["tier"])},"issuer":${quotedOrNull(p.issuer.orNull())}}"""
    }

    // A service acting for the person, under a leave of theirs (feature 073): who it is, beside the
    // principal, and nothing when the person sent their own token.
    @Get("/private/acting")
    fun acting(): String {
        val p = who()
        val acting = p.actingOrNull?.let {
            """{"project":${quoted(it.project)},"service":${quoted(it.service)},"leave":${quoted(it.leave)},""" +
                """"reference":${quoted(it.reference)},"allows":${quoted(it.allows)},""" +
                // Under a leave that allows changes, where it allows them (feature 074).
                """"allowsChanges":${it.allowsChanges()},"services":${services(it.services)}}"""
        }
        return """{"subject":${quoted(p.subject)},"acting":$acting}"""
    }

    // Answered to the person and to nobody acting for them.
    @Get("/private/mine")
    @RefusesActingServices
    fun mine(): String = "mine"

    // A read-only leave opens a GET, and a route of another method only when its author says so.
    @Post("/private/orders")
    fun place(): String = "placed"

    @Post("/private/orders/search")
    @OnlyReads
    fun search(): String = "found"

    // Marked by its author, though it records that the order was viewed.
    @Post("/private/orders/{id}/viewed")
    @OnlyReads
    fun viewed(id: String): String =
        componentClient().forEventSourcedEntity(id).call(ConformanceEntity::record).invoke("viewed")

    // Opened by a leave that allows changes here, because its author marked it; the other is not.
    @Post("/private/changes")
    @ChangesForPerson
    fun change(): String = "changed"

    @Post("/private/settings")
    fun set(): String = "set"

    // Acting for a person: the service asks for their leave, learns what became of the request, and
    // calls another service under it. A refusal is a 409 in the control plane's words.
    @Post("/private/leaves")
    fun ask(@Body reference: String): String = leave {
        """{"code":${quoted(leaves().ask(LeaveTerms.of(reference)).code)}}"""
    }

    // The same, to change what the person may at one service and nowhere else.
    @Post("/private/leaves/changing")
    fun askChanging(@Body reference: String): String {
        val at = ServiceRef.of(request().requiredQuery("project"), request().requiredQuery("service"))
        return leave { """{"code":${quoted(leaves().ask(LeaveTerms.changing(listOf(at), reference)).code)}}""" }
    }

    @Get("/private/leaves/requests/{code}")
    fun outcome(code: String): String = leave {
        when (val outcome = leaves().outcome(code)) {
            is LeaveOutcome.Open -> state("open")
            is LeaveOutcome.Declined -> state("declined")
            is LeaveOutcome.Lapsed -> state("lapsed")
            is LeaveOutcome.Given ->
                """{"state":"given","leave":${quoted(outcome.leave)},"person":${quoted(outcome.person.subject)},""" +
                    """"boundMillis":${outcome.bound.toEpochMilli()},"allows":${quoted(outcome.allows)},""" +
                    """"services":${services(outcome.services)}}"""
        }
    }

    @Post("/private/leaves/{leave}/token")
    fun token(leave: String): String = leave { """{"token":${quoted(leaves().token(leave).value)}}""" }

    @Post("/private/leaves/{leave}/call")
    fun call(leave: String): String {
        val service = request().requiredQuery("service")
        val path = request().requiredQuery("path")
        return leave { leaves().acting(leave).service(service).getText(path) }
    }

    @Post("/private/leaves/{leave}/change")
    fun changeUnder(leave: String): String {
        val service = request().requiredQuery("service")
        val path = request().requiredQuery("path")
        return leave { leaves().acting(leave).service(service).request("POST", path, null, null).text() }
    }

    // How often each service the leave names answered and refused a change under it.
    @Get("/private/leaves/{leave}/changes")
    fun changes(leave: String): String = leave {
        leaves().changes(leave).services.joinToString(",", "[", "]") {
            """{"service":${quoted("${it.service}")},"answered":${it.answered},"refused":${it.refused}}"""
        }
    }

    @Post("/private/leaves/{leave}/end")
    fun end(leave: String): String = leave {
        leaves().end(leave)
        "ended"
    }

    private fun leave(work: () -> String): String =
        try {
            work()
        } catch (refused: LeaveRefused) {
            throw ProblemException(Problem.conflict(refused.reason()))
        }

    private fun services(services: List<ServiceRef>): String =
        services.joinToString(",", "[", "]") { quoted("$it") }

    private fun state(state: String): String =
        """{"state":${quoted(state)},"leave":null,"person":null,"boundMillis":null,"allows":null,"services":[]}"""

    // The principal and the caller, sent once when the socket opens.
    @Socket("/private/socket")
    fun socket(socket: WebSocket) {
        val p = who()
        ConformanceEndpoint.socketLog.add("private:${p.subject}")
        socket.send(
            """{"subject":${quoted(p.subject)},"roles":${sortedArray(p.roles)},"caller":${quoted(callerWord(caller()))}}"""
        )
        // Read until the socket closes.
        while (socket.receiveOrNull() != null) {}
    }
}
