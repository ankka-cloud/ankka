Feature: A person, a leave and a token under it on a developer's machine and in a test
  Bringing a project up gives its services people who give leave, with no issuer for the
  developer to set up. The test kit can be a person, a service acting for a person, and the one
  who answers the leaves the service under test asks for.

  Background:
    Given a project "meetings" with the services "smith" and "orders"
    And "smith" declares that it acts for people
    And "orders" has an authenticated route "GET /orders"

  Scenario: a local project names its people and a service's leave is given by one of them with no issuer set up
    Given the local values of "meetings" name the person "ada"
    And the developer has brought "meetings" up and has set up no issuer
    And "smith" has asked for a read-only leave with the reference "meeting-42"
    When the developer gives the leave as "ada" from the command line
    Then "smith" learns that the leave was given by "ada", and its bound

  Scenario: a token under a local leave is admitted by another service of the local project with the person as its principal
    Given the developer has brought "meetings" up
    And "ada" has given "smith" a read-only leave with the reference "meeting-42"
    When "smith" sends a request to the route "GET /orders" with a token under the leave
    Then the handler is told a principal whose subject is "ada"
    And the handler reads the acting service as "smith" of the project "meetings"

  Scenario: a developer declines and ends a local leave from the command line
    Given the developer has brought "meetings" up
    And "smith" has asked for a read-only leave with the reference "meeting-42"
    And "smith" has asked for a read-only leave with the reference "meeting-43"
    When the developer declines the leave request with the reference "meeting-42" as "ada", gives the other as "ada" and then ends it
    Then "smith" learns that the leave request with the reference "meeting-42" was declined
    And "smith" is refused a token under the leave with the reference "meeting-43"

  Scenario: the test kit calls a route as a person
    Given the test kit has started "orders"
    When the test kit sends a request to the route "GET /orders" as the person "ada"
    Then the handler is told a principal whose subject is "ada"
    And the handler reads that there is no acting service

  Scenario: the test kit calls a route as a service acting for a person under a read-only leave
    Given the test kit has started "orders"
    When the test kit sends a request to the route "GET /orders" as the service "smith" acting for "ada" under a read-only leave with the reference "meeting-42"
    Then the handler is told a principal whose subject is "ada"
    And the handler reads the acting service as "smith" and the reference "meeting-42"

  Scenario Outline: the test kit gives, declines and ends the leaves the service under test asks for
    Given the test kit has started "smith"
    And "smith" has asked for a read-only leave with the reference "meeting-42"
    When the test kit <answers> as the person "ada"
    Then "smith" <learns>

    Examples:
      | answers                               | learns                                        |
      | gives the leave                       | learns that the leave was given by "ada", and its bound |
      | declines the leave                    | learns that the leave request was declined    |
      | gives the leave and then ends it      | is refused a token under the leave            |

  Scenario Outline: the test kit is a person and an acting service in every language
    Given a service "orders" written in "<language>" with an authenticated route "GET /orders"
    And the test kit of "<language>" has started "orders"
    When the test kit sends a request to the route "GET /orders" as the service "smith" acting for "ada" under a read-only leave with the reference "meeting-42"
    Then the handler is told a principal whose subject is "ada"
    And the handler reads the acting service as "smith" and the reference "meeting-42"

    Examples:
      | language   |
      | Scala      |
      | Java       |
      | Kotlin     |
      | Python     |
      | TypeScript |
      | Go         |
      | Rust       |

  Scenario: a leave that allows changes at a service of a local project is given from the command line, which says that it allows changes
    Given the local values of "meetings" name the person "ada"
    And the developer has brought "meetings" up
    And "smith" has asked for a leave that allows changes at "orders" with the reference "meeting-42"
    When the developer gives the leave as "ada" from the command line
    Then the developer is shown that the leave allows changes, at the service "orders", before they confirm
    And "smith" learns that the leave was given by "ada", and its bound

  Scenario: a token under a local leave that allows changes opens a route marked as changing for a person at the named service and no other service
    Given "orders" has an authenticated route "POST /orders" that is marked as changing for a person
    And the project has a service "ledger" with an authenticated route "POST /entries" that is marked as changing for a person
    And the developer has brought "meetings" up
    And "ada" has given "smith" a leave that allows changes at "orders" with the reference "meeting-42"
    When "smith" sends a request to each of the routes "POST /orders" of "orders" and "POST /entries" of "ledger" with a token under the leave
    Then the handler of "POST /orders" is run
    And "smith" is refused the route "POST /entries", and the refusal says that the leave does not name "ledger"

  Scenario: the test kit calls a route as a service acting for a person under a leave that allows changes at the service under test
    Given "orders" has an authenticated route "POST /orders" that is marked as changing for a person
    And the test kit has started "orders"
    When the test kit sends a request to the route "POST /orders" as the service "smith" acting for "ada" under a leave that allows changes at "orders" with the reference "meeting-42"
    Then the handler is told a principal whose subject is "ada"
    And the handler reads the acting service as "smith", the reference "meeting-42" and that the leave allows changes

  Scenario: the test kit calls a route under a leave that allows changes and does not name the service under test, and is refused
    Given "orders" has an authenticated route "POST /orders" that is marked as changing for a person
    And the test kit has started "orders"
    When the test kit sends a request to the route "POST /orders" as the service "smith" acting for "ada" under a leave that allows changes at "ledger" with the reference "meeting-42"
    Then the test kit is refused
    And no handler runs

  Scenario Outline: the test kit is an acting service under a leave that allows changes in every language
    Given a service "orders" written in "<language>" with an authenticated route "POST /orders" that is marked as changing for a person
    And the test kit of "<language>" has started "orders"
    When the test kit sends a request to the route "POST /orders" as the service "smith" acting for "ada" under a leave that allows changes at "orders" with the reference "meeting-42"
    Then the handler is told a principal whose subject is "ada"
    And the handler reads the acting service as "smith", the reference "meeting-42" and that the leave allows changes

    Examples:
      | language   |
      | Scala      |
      | Java       |
      | Kotlin     |
      | Python     |
      | TypeScript |
      | Go         |
      | Rust       |
