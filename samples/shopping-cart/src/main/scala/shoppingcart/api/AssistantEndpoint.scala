package shoppingcart.api

import ankka.core.Done
import ankka.http.{Acl, HttpEndpoint, HttpProblem}
import ankka.sdk.{ActingClients, LeaveOutcome, LeaveRefused, LeaveTerms, Leaves, ServiceClient}

import scala.concurrent.duration.DurationInt

/**
 * An assistant that reads a customer's orders for them, once they give it leave to (feature 073).
 * `ordersOf` is the service that holds the orders, `orders` of this project unless it is told.
 */
// docs:start acting-leaves
final class AssistantEndpoint(
    leaves: Leaves,
    ordersOf: ActingClients => ServiceClient = _.service("orders")
) extends HttpEndpoint("/assistant"):

  val acl: Acl = Acl.AllowAll

  // Asks for a leave for one conversation, and answers the code to show the person.
  post("/{conversation}/leave") { (conversation: String) =>
    leaves.ask(LeaveTerms(conversation, lasts = Some(1.hour))).code
  }

  // What became of it: the leave's id once it is given, which every other call names.
  get("/leaves/{code}") { (code: String) =>
    leaves.outcome(code) match
      case LeaveOutcome.Given(leave, _, _) => leave
      case LeaveOutcome.Open               => "not answered yet"
      case LeaveOutcome.Declined           => "declined"
      case LeaveOutcome.Lapsed             => "nobody answered in time"
  }

  // Reads the person's orders from another service, as the person.
  get("/orders/{leave}") { (leave: String) =>
    try ordersOf(leaves.acting(leave)).getText("/customer/orders")
    catch case refused: LeaveRefused => throw HttpProblem(403, refused.reason) // they ended it, say
  }

  // Ends the leave when the conversation is over.
  post("/leaves/{leave}/end") { (leave: String) =>
    leaves.end(leave)
    Done: Done
  }
// docs:end acting-leaves
