Feature: A request limit for every exposed service
  Every exposed service has a request limit from the moment it is exposed, without stating one:
  the installation's default request limit, counted for each service and each client address
  apart; the gateway also counts each hostname of a service, and its gRPC calls, apart. The limit is
  what an address may send at once, and it is given back evenly over the period. A request over the
  limit is refused at the gateway and reaches no instance; nothing bans the address, which has its
  whole limit again once the period has passed. An installation can name
  denied ranges, refused at every hostname. Each proxy of the gateway counts for itself, so these
  scenarios hold exactly for a gateway of one proxy.

  Background:
    Given an installation whose default request limit is "5" requests a minute
    And a deployed service "cart" that is exposed and states no protection

  Scenario: an address is answered up to the default request limit and refused beyond it
    When the client address "198.51.100.7" sends "8" requests to the hostname of "cart" at once
    Then "5" of the requests are answered by "cart"
    And "3" of the requests are refused as over the limit

  Scenario: a request refused as over the limit runs no handler and is told when to try again
    Given the client address "198.51.100.7" is over the limit at "cart"
    When the client address "198.51.100.7" sends a request to the hostname of "cart"
    Then the request is refused as over the limit
    And no handler runs
    And the refusal says when the client address may try again

  Scenario: an address over the limit at one service is answered by another service
    Given a deployed service "orders" that is exposed and states no protection
    And the client address "198.51.100.7" is over the limit at "cart"
    When the client address "198.51.100.7" sends a request to the hostname of "orders"
    Then the request is answered by "orders"

  Scenario: one address over the limit leaves another address answered
    Given the client address "198.51.100.7" is over the limit at "cart"
    When the client address "198.51.100.8" sends a request to the hostname of "cart"
    Then the request is answered by "cart"

  Scenario: an address over the limit is answered again once the minute has passed
    Given the client address "198.51.100.7" is over the limit at "cart"
    When a minute has passed
    Then a request from the client address "198.51.100.7" to the hostname of "cart" is answered by "cart"

  Scenario: the default request limit holds at a custom hostname
    Given "cart" holds the custom hostname "app.example.com" and it is serving
    When the client address "198.51.100.7" sends "8" requests to "app.example.com" at once
    Then "5" of the requests are answered by "cart"
    And "3" of the requests are refused as over the limit

  Scenario: a gRPC call from outside is counted as a request is
    Given "cart" declares gRPC
    When the client address "198.51.100.7" makes "8" gRPC calls to the hostname of "cart" at once
    Then "5" of the calls are answered by "cart"
    And "3" of the calls are refused as over the limit

  Scenario: a call between services of the installation is never counted
    Given a deployed service "orders" of the same project
    When "orders" calls "cart" "8" times at once
    Then every call is answered by "cart"

  Scenario: an address in the installation's denied ranges is refused at every hostname
    Given the installation's denied ranges hold "203.0.113.0/24"
    When the client address "203.0.113.9" sends a request to the hostname of "cart"
    Then the request is refused as not admitted
    And no handler runs

  Scenario: an address outside the denied ranges is answered
    Given the installation's denied ranges hold "203.0.113.0/24"
    When the client address "198.51.100.7" sends a request to the hostname of "cart"
    Then the request is answered by "cart"

  Scenario: the installation reports its default request limit and its limit ceiling
    Given the installation's limit ceiling is "50" requests a minute
    When a caller with a token reads the installation
    Then the installation reports its default request limit as "5" requests a minute
    And its limit ceiling as "50" requests a minute

  Scenario: an installation that states no limits has the platform's
    Given an installation that states neither a default request limit nor a limit ceiling
    When a caller with a token reads the installation
    Then the installation reports its default request limit as "1200" requests a minute
    And its limit ceiling as "12000" requests a minute

  Scenario: a local platform has a default request limit no developer's own use reaches
    Given a local platform
    When a caller with a token reads the installation
    Then the installation reports its default request limit as "60000" requests a minute
    And its limit ceiling as "60000" requests a minute

  Scenario: the gateway closes a connection that sends no complete request
    Given a connection from the internet to the gateway that has sent no complete request
    When the gateway's wait for a request has passed
    Then the gateway closes the connection

  Scenario: the gateway closes a connection that sends nothing
    Given a connection from the internet to the gateway that has sent nothing
    When the gateway's wait for a connection with no request has passed
    Then the gateway closes the connection
