Feature: A service's own request limits
  A descriptor may state a service's protection: a request limit for the whole service, in place of
  the installation's default, and path rules that give the requests under a path a request limit
  of their own, for every method or for the methods the rule names. Every limit is per client
  address and at most the installation's limit ceiling. The protection holds at the derived
  hostname and at every custom hostname, takes effect without restarting an instance, and cannot
  leave a service with no limit.

  Background:
    Given an installation whose default request limit is "5" requests a minute and whose limit ceiling is "50" requests a minute
    And a deployed service "cart" that is exposed

  Scenario: a service that states a request limit is held to it in place of the default
    Given a member has applied a descriptor of "cart" that states a request limit of "10" requests a minute
    When the client address "198.51.100.7" sends "12" requests to the hostname of "cart" within a minute
    Then "10" of the requests are answered by "cart"
    And "2" of the requests are refused as over the limit

  Scenario Outline: a request limit above the installation's limit ceiling is refused when applied
    When a member applies a descriptor of "cart" that states a request limit of "<requests>" requests a <period>
    Then the member is refused
    And the refusal names the limit ceiling of "50" requests a minute
    And "cart" is unchanged

    Examples:
      | requests | period |
      | 51       | minute |
      | 1        | second |
      | 3001     | hour   |

  Scenario: a path rule's request limit above the limit ceiling is refused when applied
    When a member applies a descriptor of "cart" with a path rule for "/login" that states a request limit of "51" requests a minute
    Then the member is refused
    And the refusal names the limit ceiling of "50" requests a minute

  Scenario: a path rule's request limit counts only the requests under its path
    Given a member has applied a descriptor of "cart" with a path rule for "/login" that states a request limit of "2" requests a minute
    When the client address "198.51.100.7" sends "3" requests under "/login" and "3" requests under "/items" within a minute
    Then the third request under "/login" is refused as over the limit
    And every other request is answered by "cart"

  Scenario: a path rule that names methods counts only requests with those methods
    Given a member has applied a descriptor of "cart" with a path rule for "/login" and the method "POST" that states a request limit of "2" requests a minute
    When the client address "198.51.100.7" sends "3" requests with the method "POST" and "3" with the method "GET" under "/login" within a minute
    Then the third request with the method "POST" is refused as over the limit
    And every request with the method "GET" is answered by "cart"

  Scenario Outline: a path rule matches a path by whole elements
    Given a member has applied a descriptor of "cart" with a path rule for "/login" that states a request limit of "1" requests a minute
    And the client address "198.51.100.7" has sent a request to "/login" within the minute
    When the client address "198.51.100.7" sends a request to "<path>"
    Then the request is <outcome>

    Examples:
      | path          | outcome                   |
      | /login        | refused as over the limit |
      | /login/       | refused as over the limit |
      | /login/reset  | refused as over the limit |
      | /logins       | answered by "cart"        |
      | /login-status | answered by "cart"        |

  Scenario: the path rule with the longest path decides
    Given a member has applied a descriptor of "cart" with a path rule for "/shop" that states a request limit of "1" requests a minute and a path rule for "/shop/orders" that states a request limit of "3" requests a minute
    When the client address "198.51.100.7" sends "3" requests under "/shop/orders" within a minute
    Then every request is answered by "cart"

  Scenario: a request counted by a path rule is not counted against the service's request limit
    Given a member has applied a descriptor of "cart" that states a request limit of "3" requests a minute and a path rule for "/login" that states a request limit of "3" requests a minute
    When the client address "198.51.100.7" sends "3" requests under "/login" and "3" requests under "/items" within a minute
    Then every request is answered by "cart"

  Scenario: a changed request limit holds within a minute and restarts no instance
    Given a member has applied a descriptor of "cart" that states a request limit of "10" requests a minute
    When a member applies a descriptor of "cart" that differs only in stating a request limit of "2" requests a minute
    Then within "60" seconds the third request in a minute from the client address "198.51.100.7" to the hostname of "cart" is refused as over the limit
    And no instance of "cart" is restarted

  Scenario: a service's request limits hold at its custom hostnames
    Given "cart" holds the custom hostname "app.example.com" and it is serving
    And a member has applied a descriptor of "cart" that states a request limit of "2" requests a minute
    When the client address "198.51.100.7" sends "3" requests to "app.example.com" within a minute
    Then the third request is refused as over the limit

  Scenario: protection stated for a service that is not exposed holds once it is exposed
    Given a deployed service "orders" that is not exposed
    And a member has applied a descriptor of "orders" that states a request limit of "2" requests a minute
    When a member exposes "orders"
    Then the third request in a minute from the client address "198.51.100.7" to the hostname of "orders" is refused as over the limit

  Scenario: a service whose descriptor no longer states protection has the default again
    Given a member has applied a descriptor of "cart" that states a request limit of "10" requests a minute
    When a member applies a descriptor of "cart" that states no protection
    Then within "60" seconds the sixth request in a minute from the client address "198.51.100.7" to the hostname of "cart" is refused as over the limit

  Scenario: an unexposed service leaves nothing of its protection at the gateway
    Given a member has applied a descriptor of "cart" with a path rule for "/login" that states a request limit of "2" requests a minute
    When a member unexposes "cart"
    Then the gateway holds nothing for "cart"

  Scenario Outline: a descriptor whose protection is malformed is refused when applied
    When a member applies a descriptor of "cart" whose protection <fault>
    Then the member is refused
    And the refusal names <field> and says <why>
    And "cart" is unchanged

    Examples:
      | fault                                                             | field                           | why                                              |
      | has "17" path rules                                               | the path rules                  | that a service has at most "16" path rules       |
      | has a path rule for "login"                                       | the path of the path rule       | that a path starts with "/"                      |
      | has a path rule for "/a b"                                        | the path of the path rule       | that the path is not a path                      |
      | states a request limit of "0" requests a minute                   | the request limit               | that a request limit is at least "1" request     |
      | states a request limit of "5" requests a "day"                    | the period of the request limit | that the period is a second, a minute or an hour |
      | has a path rule that states neither a request limit nor admitted ranges | the path rule             | that a path rule states one of them              |
      | has two path rules for "/login" and every method                  | the second path rule            | that "/login" already has a path rule            |
      | has two path rules for "/login" that both name the method "POST"  | the second path rule            | that "/login" already has a path rule            |
      | has a path rule that names methods and states no request limit    | the methods of the path rule    | that methods belong to a request limit           |
      | has a path rule that names the method "FETCH"                     | the methods of the path rule    | that "FETCH" is not a method                     |
      | has a path rule that names no method in its list of methods       | the methods of the path rule    | that the list is empty                           |

  Scenario: a lowered limit ceiling leaves a service's request limit until its descriptor is next applied
    Given a member has applied a descriptor of "cart" that states a request limit of "40" requests a minute
    When a platform administrator lowers the limit ceiling to "20" requests a minute
    Then "cart" still has a request limit of "40" requests a minute
    And a member who applies the same descriptor of "cart" again is refused
