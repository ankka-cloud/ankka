Feature: A leave that allows changes at the services it names
  A service that acts for people asks for a leave that allows changes and names the services it
  may change something at. At a named service the leave opens what a read-only leave opens and
  the routes marked as changing for a person. Everywhere else, the control plane included, it
  opens nothing.

  Background:
    Given the projects "meetings", "instance" and "shop" of the organization "acme"
    And a deployed service "smith" in "meetings" that declares that it acts for people
    And a deployed service "core" in "instance" that lists the installation's issuer
    And an authenticated route "POST /changes" of "core" that is marked as changing for a person
    And an authenticated route "POST /settings" of "core"
    And an authenticated route "GET /changes" of "core"
    And a deployed service "orders" in "shop" that lists the installation's issuer
    And an authenticated route "POST /orders" of "orders" that is marked as changing for a person
    And an authenticated route "GET /orders" of "orders"
    And "ada" is a member of "acme"
    And "ada" has given "smith" a leave that allows changes at "core" of "instance" with the reference "meeting-42"

  Scenario: a service asks for a leave that allows changes at the services it names
    When "smith" asks for a leave that allows changes at "core" of "instance" with the reference "meeting-43"
    Then "smith" is given an address and a code for the person
    And "smith" is told until when the leave request stays open

  Scenario: a leave that allows changes cannot name the control plane
    When "smith" asks for a leave that allows changes at the control plane
    Then "smith" is refused
    And the refusal says that a leave cannot name the control plane

  Scenario: a leave that names more services than a leave may name is refused, naming how many it may
    When "smith" asks for a leave that allows changes at "11" services
    Then "smith" is refused
    And the refusal names the limit of "10" named services

  Scenario Outline: a leave that allows changes states no reach and is refused when it states one
    When "smith" asks for <leave>
    Then "smith" is refused
    And the refusal says that <why>

    Examples:
      | leave                                                                                         | why                                           |
      | a leave that allows changes at "core" of "instance" and that reaches the organization "acme" | a leave that allows changes states no reach   |
      | a read-only leave that names "core" of "instance"                                             | a read-only leave names no service            |

  Scenario: a token under a leave that allows changes carries that it allows changes and the services it names
    When "smith" takes a token under the leave
    Then the subject of the token is "ada"
    And the token names "smith" of "meetings" as the acting service
    And the token carries the reference "meeting-42", that the leave allows changes, and the named service "core" of "instance"

  Scenario: a leave that allows changes opens a route marked as changing for a person at a named service
    When "smith" sends a request to the route "POST /changes" of "core" with a token under the leave
    Then the handler is run
    And "smith" holds no grant on any route of "core"

  Scenario: the handler reads the person, the acting service, the reference and that the leave allows changes
    Given "smith" has taken a token under the leave
    When "smith" sends a request to the route "POST /changes" of "core" with that token
    Then the handler is told a principal whose subject is "ada"
    And the handler reads the acting service as "smith" of the project "meetings"
    And the handler reads the reference "meeting-42" and that the leave allows changes

  Scenario: a leave that allows changes is refused on a route of a named service that changes something and is not marked
    When "smith" sends a request to the route "POST /settings" of "core" with a token under the leave
    Then "smith" is refused
    And the refusal says that the route is not marked as changing for a person
    And no handler runs

  Scenario: a leave that allows changes opens at a named service what a read-only leave opens
    Given an authenticated route "POST /changes/search" of "core" that is marked as only reading
    When "smith" sends a request to each of the routes "GET /changes" and "POST /changes/search" of "core" with a token under the leave
    Then the handler of each is run

  Scenario Outline: a leave that allows changes opens no route of a service it does not name
    When "smith" sends a request to the route "<route>" of "orders" with a token under the leave
    Then "smith" is refused
    And the refusal says that the leave does not name "orders"
    And no handler runs

    Examples:
      | route        |
      | POST /orders |
      | GET /orders  |

  Scenario Outline: a token under a leave that allows changes is refused on every route of the control plane
    When "smith" <does> with a token under the leave
    Then "smith" is refused
    And the refusal says that a leave that allows changes opens nothing of the control plane

    Examples:
      | does                                    |
      | lists the projects                      |
      | asks for the project "instance"         |
      | pauses the service "core"               |
      | creates the project "store" in "acme"   |

  Scenario: a read-only leave is refused on a route marked as changing for a person
    Given "ada" has given "smith" a read-only leave with the reference "meeting-41"
    When "smith" sends a request to the route "POST /changes" of "core" with a token under the leave with the reference "meeting-41"
    Then "smith" is refused
    And the refusal says that the leave is read only
    And no handler runs

  Scenario: a route that refuses acting services refuses a leave that allows changes
    Given an authenticated route "POST /changes/mine" of "core" that refuses acting services
    When "smith" sends a request to the route "POST /changes/mine" of "core" with a token under the leave
    Then "smith" is refused
    And no handler runs

  Scenario: a leave that allows changes opens a gRPC method marked as changing for a person, and no socket and no MCP tool
    Given "core" has a gRPC endpoint for the service definition "ChangeService" whose ACL admits tokens, with the method "Confirm" marked as changing for a person
    And "core" has a socket route "/changes/events" and an MCP endpoint with the tool "confirm_change", each of whose ACL admits tokens
    When "smith" presents a token under the leave to each
    Then the call to the method "Confirm" of "ChangeService" ends with the status "ok"
    And the call to the method "Discard" of "ChangeService" ends with the status "permission denied"
    And the socket is not opened and the tool "confirm_change" is not run

  Scenario: a person who is not a member of a named service's organization gives a leave that names it, and it opens that service
    Given an organization "forge" with the project "works", in which the service "kiln" is deployed
    And "kiln" lists the installation's issuer and has an authenticated route "POST /firings" that is marked as changing for a person
    And "ada" is not a member of "forge"
    And "ada" has given "smith" a leave that allows changes at "kiln" of "works" with the reference "meeting-44"
    When "smith" sends a request to the route "POST /firings" of "kiln" with a token under the leave with the reference "meeting-44"
    Then the handler is run
    And the handler is told a principal whose subject is "ada"

  Scenario: a leave that names a service that does not exist is given and opens nothing
    Given "instance" has no service "ghost"
    And "smith" has asked for a leave that allows changes at "ghost" of "instance" with the reference "meeting-45"
    When "ada" gives the leave
    Then "smith" learns that the leave was given by "ada", and its bound
    And a request from "smith" to the route "POST /changes" of "core" with a token under the leave with the reference "meeting-45" is refused

  Scenario: a person holds a read-only leave and a leave that allows changes with one service, and each opens only its own
    Given "ada" has given "smith" a read-only leave with the reference "meeting-41"
    When "smith" lists the projects with a token under the leave with the reference "meeting-41"
    Then "smith" is shown the projects "meetings", "instance" and "shop"
    And a request from "smith" to the route "POST /changes" of "core" with a token under the leave with the reference "meeting-42" is served
    And "ada" has given "smith" two leaves

  Scenario: a token under a leave that allows changes opens nothing for a service it does not name as acting
    Given a deployed service "scribe" in "meetings" that declares that it acts for people
    When "scribe" sends a request to the route "POST /changes" of "core" with a token under the leave "ada" gave "smith"
    Then "scribe" is refused
    And no handler runs

  Scenario: a service of a release before leaves that allow changes opens no route that changes something to a token under one
    Given a deployed service "ledger" in "instance" of a release before leaves that allow changes, which lists the installation's issuer
    And the authenticated routes "POST /entries" and "GET /entries" of "ledger"
    And "ada" has given "smith" a leave that allows changes at "ledger" of "instance" with the reference "meeting-46"
    When "smith" sends a request to each of the routes "POST /entries" and "GET /entries" of "ledger" with a token under the leave with the reference "meeting-46"
    Then "smith" is refused each
    And no handler runs

  Scenario: a service of a release before leaves that allow changes opens nothing to a token under one that does not name it
    Given a deployed service "ledger" in "instance" of a release before leaves that allow changes, which lists the installation's issuer
    And the authenticated routes "POST /entries" and "GET /entries" of "ledger"
    When "smith" sends a request to each of the routes "POST /entries" and "GET /entries" of "ledger" with a token under the leave
    Then "smith" is refused each
    And no handler runs
