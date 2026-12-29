package shoppingcart.api

import ankka.http.{Acl, HttpEndpoint}

/**
 * A signed-in customer's orders, read by them or by a service acting for them (feature 073).
 * `authenticate` is `Oidc.authenticate()`, for the issuers the service's descriptor lists.
 */
final class CustomerOrdersEndpoint(authenticate: Acl) extends HttpEndpoint("/customer"):

  val acl: Acl = authenticate

  // docs:start acting-service
  // The principal is the person either way; `acting` is the service that asked for them.
  get("/orders") { () =>
    principal.acting match
      case Some(service) =>
        s"the orders of ${principal.subject}, read by ${service.project}/${service.service} " +
          s"for ${service.reference}"
      case None => s"the orders of ${principal.subject}"
  }
  // docs:end acting-service

  // docs:start acting-marks
  // A search that is a POST: it changes nothing, so a read-only leave opens it.
  onlyReading {
    described(_.answersForCaller) {
      postBody("/orders/search")((text: String) => s"${principal.subject}'s orders of $text")
    }
  }

  // Answered to the person's own token, and to no service acting for them.
  refusingActingServices {
    get("/addresses")(() => "1 Analytical Row")
  }
  // docs:end acting-marks

  // docs:start acting-change-route
  // Places an order as the person. A leave that allows changes opens it where it names this
  // service, because the route says so. A read-only leave does not open it.
  changingForPerson {
    post("/orders")(() => s"placed for ${principal.subject}")
  }
  // docs:end acting-change-route

  // No mark, and not a GET: no leave opens it. The person changes their address themselves.
  post("/addresses")(() => "moved")
