Feature: What a member is shown of a service's protection
  A member who reads a service is shown the request limit that holds for it, each path rule, and
  whether the gateway has accepted them. A path rule the gateway has not accepted is shown as not
  holding, with the gateway's reason, and a closed path stays closed meanwhile.

  Background:
    Given an installation whose default request limit is "5" requests a minute
    And a deployed service "cart" that is exposed

  Scenario: a member is shown a service's request limit and path rules and that they hold
    Given a member has applied a descriptor of "cart" that states a request limit of "10" requests a minute and a path rule for "/admin" whose admitted ranges are "203.0.113.0/24"
    When a member reads the service "cart"
    Then the member is shown the request limit of "10" requests a minute
    And the member is shown the path rule for "/admin" and its admitted ranges
    And the member is shown that the protection holds

  Scenario: a member is shown the default request limit of a service that states no protection
    When a member reads the service "cart"
    Then the member is shown the request limit of "5" requests a minute, as the installation's default

  Scenario: a member is shown protection the gateway has not accepted, and why
    Given a member has applied a descriptor of "cart" with a path rule for "/admin" whose admitted ranges are "203.0.113.0/24"
    And the gateway has not accepted the protection of "cart"
    When a member reads the service "cart"
    Then the member is shown that the protection does not hold
    And the member is shown the gateway's reason

  Scenario: a closed path the gateway has not accepted answers nobody from outside
    Given a member has applied a descriptor of "cart" with a path rule for "/admin" whose admitted ranges are "203.0.113.0/24"
    And the gateway has not accepted the protection of "cart"
    When the client address "198.51.100.7" sends a request to "/admin/accounts" of "cart"
    Then the request reaches no instance of "cart"

  Scenario: a member is shown that the protection of a service that is not exposed holds nowhere yet
    Given a deployed service "orders" that is not exposed
    And a member has applied a descriptor of "orders" that states a request limit of "10" requests a minute
    When a member reads the service "orders"
    Then the member is shown the request limit of "10" requests a minute
    And the member is shown that it holds once "orders" is exposed
