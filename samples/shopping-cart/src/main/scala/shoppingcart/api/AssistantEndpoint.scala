package shoppingcart.api

import ankka.core.Done
import ankka.http.{Acl, HttpEndpoint, HttpProblem}
import ankka.sdk.{
  ActingClients,
  LeaveOutcome,
  LeaveRefused,
  LeaveTerms,
  Leaves,
  ServiceClient,
  ServiceRef
}

import scala.concurrent.duration.DurationInt

/**
 * An assistant that reads a customer's orders for them, once they give it leave to (feature 073),
 * and places one, once they give it a leave that allows changes (feature 074). `authenticate` is
 * `Oidc.authenticate()`, for the issuers the service's descriptor lists, and `ordersOf` the service
 * that holds the orders, `orders` of this project unless it is told. `shop` is that service as a
 * leave names it, by its project and its name.
 */
// docs:start acting-leaves
final class AssistantEndpoint(
    leaves: Leaves,
    authenticate: Acl,
    ordersOf: ActingClients => ServiceClient = _.service("orders"),
    shop: ServiceRef = ServiceRef("shop", "orders")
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
      case _: LeaveOutcome.Given => "given"
      case LeaveOutcome.Open     => "not answered yet"
      case LeaveOutcome.Declined => "declined"
      case LeaveOutcome.Lapsed   => "nobody answered in time"
  }

  // The leave given under a code, to the person who gave it and to nobody else.
  private def givenByCaller(code: String): String =
    leaves.outcome(code) match
      case answer: LeaveOutcome.Given
          if request.principal.exists(_.subject == answer.person.subject) =>
        answer.leave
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

  // docs:start acting-change-ask
  // Asks to change what the person may change at the orders service, and nowhere else.
  post("/{conversation}/leave/orders") { (conversation: String) =>
    leaves.ask(LeaveTerms.changing(Seq(shop), conversation)).code
  }

  // Places an order as the person. The orders service decides, and may refuse.
  post("/orders/{code}/place") { (code: String) =>
    val leave = givenByCaller(code)
    try
      val orders = leaves.acting(leave).service(shop.project, shop.name)
      val answer = orders.request("POST", "/customer/orders")
      if answer.status != 200 then throw HttpProblem(answer.status, answer.text)
      answer.text
    catch case refused: LeaveRefused => throw HttpProblem(403, refused.reason)
  }

  // How often the orders service made a change under the leave, and how often it was refused.
  get("/orders/{code}/changes") { (code: String) =>
    leaves
      .changes(givenByCaller(code))
      .services
      .map(at => s"${at.service.name}: ${at.answered} made, ${at.refused} refused")
      .mkString(", ")
  }
  // docs:end acting-change-ask
