Feature: A service's route admits a token under a leave and tells who is acting
  A route that authenticates with the installation's issuer admits a token under a leave as it
  admits the person's own. The handler reads the person as the principal and the acting service
  beside it, and the route's author may refuse an acting service. A read-only leave opens a route
  that only reads: one whose method is GET or HEAD, or one its author marked as only reading. The
  acting service needs no grant, and gains none.

  Background:
    Given the projects "meetings" and "shop" of the organization "acme"
    And a deployed service "smith" in "meetings" that declares that it acts for people
    And a deployed service "orders" in "shop" that lists the installation's issuer
    And an authenticated route "GET /orders" of "orders"
    And no grant to "smith" on any route of "orders"
    And "ada" has given "smith" a read-only leave with the reference "meeting-42"

  Scenario: an authenticated route admits a token under a leave and tells its handler the person as the principal
    When "smith" sends a request to the route "GET /orders" with a token under the leave
    Then the handler is run
    And the handler is told a principal whose subject is "ada"

  Scenario: the handler reads the acting service, the leave's reference and that the leave is read only beside the principal
    Given "smith" has taken a token under the leave
    When "smith" sends a request to the route "GET /orders" with that token
    Then the handler reads the acting service as "smith" of the project "meetings"
    And the handler reads the reference "meeting-42" and that the leave is read only

  Scenario: a handler given a person's own token reads no acting service
    When "ada" sends a request to the route "GET /orders" with her own token
    Then the handler is told a principal whose subject is "ada"
    And the handler reads that there is no acting service

  Scenario: a route whose author refuses acting services refuses a token under a leave and admits the person's own
    Given an authenticated route "GET /orders/mine" of "orders" that refuses acting services
    When "smith" sends a request to the route "GET /orders/mine" with a token under the leave
    Then "smith" is refused
    And no handler runs
    And a request from "ada" to the route "GET /orders/mine" with her own token is served

  Scenario Outline: a read-only leave opens a route whose method is GET or HEAD
    Given an authenticated route "GET /orders/{id}" of "orders"
    When "smith" sends a "<method>" request to "/orders/{id}" with a token under the leave
    Then the handler is run

    Examples:
      | method |
      | GET    |
      | HEAD   |

  Scenario Outline: a read-only leave is refused on a route of another method, saying the leave is read only
    Given an authenticated route "<route>" of "orders"
    When "smith" sends a request to the route "<route>" with a token under the leave
    Then "smith" is refused
    And the refusal says that the leave is read only
    And no handler runs

    Examples:
      | route               |
      | POST /orders        |
      | PUT /orders/{id}    |
      | PATCH /orders/{id}  |
      | DELETE /orders/{id} |

  Scenario: a read-only leave opens a route of another method that its author marked as only reading
    Given an authenticated route "POST /orders/search" of "orders" that is marked as only reading
    When "smith" sends a request to the route "POST /orders/search" with a token under the leave
    Then the handler is run

  Scenario: a read-only leave is refused on a gRPC method, a socket and an MCP tool, and opens a gRPC method marked as only reading
    Given "orders" has a gRPC endpoint for the service definition "OrderService" whose ACL admits tokens, with the method "Find" marked as only reading
    And "orders" has a socket route "/orders/events" and an MCP endpoint with the tool "list_orders", each of whose ACL admits tokens
    When "smith" presents a token under the leave to each
    Then the call to the method "Find" of "OrderService" ends with the status "ok"
    And the call to the method "Place" of "OrderService" ends with the status "permission denied"
    And the socket is not opened and the tool "list_orders" is not run
    And each refusal says that the leave is read only

  Scenario: a service of another project, acting for a person, is served a route the person's token opens with no grant
    Given a request from "ada" to the route "GET /orders" with her own token is served
    When "smith" sends a request to the route "GET /orders" with a token under the leave
    Then the handler is run
    And "smith" holds no grant on any route of "orders"

  Scenario: a token under a leave opens nothing on a route that admits by calling workload
    Given a route "GET /orders/internal" of "orders" whose ACL admits only the service "billing"
    When "smith" sends a request to the route "GET /orders/internal" with a token under the leave
    Then "smith" is refused
    And no handler runs

  Scenario: a leave for named organizations opens no route of a service of another organization
    Given a deployed service "results" of the organization "globex" that lists the installation's issuer, with an authenticated route "GET /results"
    And "ada" has given "smith" a read-only leave with the reference "meeting-43" that reaches the organization "acme"
    When "smith" sends a request to the route "GET /results" of "results" with a token under the leave with the reference "meeting-43"
    Then "smith" is refused
    And no handler runs

  Scenario: a stream answered under a leave is ended when the token's life is over
    Given an authenticated route "GET /orders/feed" of "orders", which answers as a stream
    And "smith" is being answered a stream by "GET /orders/feed" with a token under the leave
    When "5" minutes have passed since the token was issued
    Then the stream is ended

  Scenario: a service that does not list the installation's issuer challenges a token under a leave
    Given a deployed service "ledger" in "shop" that lists only the issuer "customers", with an authenticated route "GET /ledger"
    When "smith" sends a request to the route "GET /ledger" of "ledger" with a token under the leave
    Then the request is challenged
    And no handler runs

  Scenario: an event recorded by a handler run under a leave is attributed to the person, the acting service and the reference
    Given an authenticated route "GET /orders/{id}/viewed" of "orders" that is marked as only reading and whose handler records an event
    When "smith" sends a request to the route "GET /orders/{id}/viewed" with a token under the leave
    Then the attribution of the event names "ada"
    And the attribution names the acting service "smith" of "meetings" and the reference "meeting-42"

  Scenario: a request made under a leave is traced with the acting service and the leave
    Given a trace is kept of every request to "orders"
    When "smith" sends a request to the route "GET /orders" with a token under the leave
    Then the trace of the request names the acting service "smith" of "meetings"
    And the trace names the leave
