Feature: A GET route answers HEAD
  A request with the method HEAD to a route whose method is GET is answered as the GET would be,
  with everything but its body. The route's ACL decides it as it decides a GET, and the handler
  is run as for a GET, whichever language the service is written in.

  Background:
    Given a service "orders" with an HTTP endpoint for the path "/orders"
    And the route "GET /orders/{id}" of "orders"

  Scenario: a HEAD request to a GET route is answered as the GET is, with no body
    When a caller sends a "HEAD" request to "/orders/7"
    Then the request is answered as a "GET" request to "/orders/7" is answered
    And the answer has no body

  Scenario: a HEAD request is decided by the ACL of the GET route
    Given the route "GET /orders/{id}" has an ACL that admits only the service "web"
    When the service "billing" sends a "HEAD" request to "/orders/7"
    Then "billing" is refused
    And no handler runs

  Scenario: a HEAD request to a path with no GET route is answered as a method the path does not have
    Given the route "POST /orders" of "orders"
    When a caller sends a "HEAD" request to "/orders"
    Then the caller is told the path does not have that method

  Scenario: a route that answers as a stream and a socket route do not answer HEAD
    Given the route "GET /orders/feed" of "orders", which answers as a stream
    And the socket route "/orders/events" of "orders"
    When a caller sends a "HEAD" request to "/orders/feed" and to "/orders/events"
    Then the caller is told each path does not have that method

  Scenario Outline: a GET route answers HEAD in every language
    Given a service "orders" written in "<language>" with the route "GET /orders/{id}"
    When a caller sends a "HEAD" request to "/orders/7"
    Then the handler of "GET /orders/{id}" is run
    And the answer has no body

    Examples:
      | language   |
      | Scala      |
      | Java       |
      | Kotlin     |
      | Python     |
      | TypeScript |
      | Go         |
      | Rust       |
