package shoppingcart.api

import ankka.core.Done
import ankka.http.{Acl, HttpEndpoint, HttpProblem}
import ankka.sdk.{ActingClients, LeaveOutcome, LeaveRefused, LeaveTerms, Leaves, ServiceClient}

import scala.concurrent.duration.DurationInt

/**
 * An assistant that reads a customer's orders for them, once they give it leave to (feature 073).
 * `authenticate` is `Oidc.authenticate()`, for the issuers the service's descriptor lists, and
 * `ordersOf` the service that holds the orders, `orders` of this project unless it is told.
 */
// docs:start acting-leaves
final class AssistantEndpoint(
    leaves: Leaves,
    authenticate: Acl,
    ordersOf: ActingClients => ServiceClient = _.service("orders")
) extends HttpEndpoint("/assistant"):

  // Only somebody signed in asks: what is read for a person is answered to that person.
  val acl: Acl = authenticate

  // Asks for a leave for one conversation, and answers the code to show the person.
  post("/{conversation}/leave") { (conversation: String) =>
    leaves.ask(LeaveTerms(conversation, lasts = Some(1.hour))).code
  }

  // What became of it. Once it is given, the outcome names the leave and the person it is from.
  get("/leaves/{code}") { (code: String) =>
    leaves.outcome(code) match
      case LeaveOutcome.Given(_, _, _) => "given"
      case LeaveOutcome.Open           => "not answered yet"
      case LeaveOutcome.Declined       => "declined"
      case LeaveOutcome.Lapsed         => "nobody answered in time"
  }

  // The leave given under a code, to the person who gave it and to nobody else.
  private def givenByCaller(code: String): String =
    leaves.outcome(code) match
      case LeaveOutcome.Given(leave, person, _)
          if request.principal.exists(_.subject == person.subject) =>
        leave
      case _ => throw HttpProblem(403, "you gave no leave under this code")

  // Reads the person's orders from another service, as the person.
  get("/orders/{code}") { (code: String) =>
    val leave = givenByCaller(code)
    try ordersOf(leaves.acting(leave)).getText("/customer/orders")
    catch case refused: LeaveRefused => throw HttpProblem(403, refused.reason) // they ended it, say
  }

  // Ends the leave when the conversation is over.
  post("/leaves/{code}/end") { (code: String) =>
    leaves.end(givenByCaller(code))
    Done: Done
  }
// docs:end acting-leaves
