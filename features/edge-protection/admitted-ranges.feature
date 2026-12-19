Feature: A path of a service closed to all but admitted ranges
  A path rule may name admitted ranges: the only client addresses that may send a request under
  its path, whatever the method. Any other address is refused at the gateway and no handler runs.
  Admitted ranges say where a request may come from and never who sent it: the service's ACL
  still decides that. The path is matched as the service itself would read it, so no way of
  writing a closed path gets past the rule.

  Background:
    Given an installation
    And a deployed service "cart" that is exposed
    And a member has applied a descriptor of "cart" with a path rule for "/admin" whose admitted ranges are "203.0.113.0/24"

  Scenario: an address inside the admitted ranges reaches a closed path
    When the client address "203.0.113.9" sends a request to "/admin/accounts" of "cart"
    Then the request is answered by "cart"

  Scenario: an address outside the admitted ranges is refused at a closed path and no handler runs
    When the client address "198.51.100.7" sends a request to "/admin/accounts" of "cart"
    Then the request is refused as not admitted
    And no handler runs

  Scenario: a path that is not closed answers any address
    When the client address "198.51.100.7" sends a request to "/items" of "cart"
    Then the request is answered by "cart"

  Scenario: an admitted address must still satisfy the ACL
    Given the route "/admin/accounts" of "cart" has an ACL that admits only a caller with a token
    When the client address "203.0.113.9" sends a request with no token to "/admin/accounts" of "cart"
    Then the request is refused by "cart" as it is without the path rule

  Scenario Outline: no way of writing a closed path gets past its path rule
    Given "cart" serves "<written>" by a handler of a route under "/admin"
    When the client address "198.51.100.7" sends a request to "<written>" of "cart"
    Then no handler of a route under "/admin" runs

    Examples:
      | written            |
      | /%61dmin/accounts     |
      | //admin/accounts      |
      | /admin//accounts      |
      | /items/../admin/accounts |
      | /items/%2e%2e/admin/accounts |
      | /admin;x=1/accounts   |
      | /ADMIN/accounts       |

  Scenario: a path rule with admitted ranges and a request limit applies both
    Given a member has applied a descriptor of "cart" with a path rule for "/admin" whose admitted ranges are "203.0.113.0/24" and that states a request limit of "2" requests a minute
    When the client address "203.0.113.9" sends "3" requests under "/admin" within a minute
    Then the third request is refused as over the limit

  Scenario: a path rule for the whole service closes every path
    Given a member has applied a descriptor of "cart" with a path rule for "/" whose admitted ranges are "203.0.113.0/24"
    When the client address "198.51.100.7" sends a request to "/items" of "cart"
    Then the request is refused as not admitted

  Scenario: a closed path is closed at a custom hostname
    Given "cart" holds the custom hostname "app.example.com" and it is serving
    When the client address "198.51.100.7" sends a request to "/admin/accounts" at "app.example.com"
    Then the request is refused as not admitted

  Scenario: a call from another service of the installation is decided by the ACL alone
    Given a deployed service "orders" of the same project that the ACL of "cart" admits
    When "orders" calls a route under "/admin" of "cart"
    Then the call is answered by "cart"

  Scenario: an address in the denied ranges is refused where a path rule admits it
    Given the installation's denied ranges hold "203.0.113.9/32"
    When the client address "203.0.113.9" sends a request to "/admin/accounts" of "cart"
    Then the request is refused as not admitted

  Scenario Outline: a descriptor whose admitted ranges are malformed is refused when applied
    When a member applies a descriptor of "cart" with a path rule for "/admin" whose admitted ranges <fault>
    Then the member is refused
    And the refusal names the admitted ranges of the path rule and says <why>
    And "cart" is unchanged

    Examples:
      | fault                  | why                                          |
      | are "office"           | that "office" is not a range                 |
      | are "203.0.113.0/33"   | that "203.0.113.0/33" is not a range         |
      | are an empty list      | that the list is empty                       |
      | number "33"            | that a path rule has at most "32" ranges     |

  Scenario Outline: a range may be of either family of addresses
    When a member applies a descriptor of "cart" with a path rule for "/admin" whose admitted ranges are "<range>"
    Then the descriptor is accepted

    Examples:
      | range           |
      | 203.0.113.0/24  |
      | 203.0.113.9     |
      | 2001:db8::/32   |
