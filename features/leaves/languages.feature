Feature: Acting for a person in every language
  A handler reads the principal and the acting service, a route refuses acting services, and a
  service asks for a leave, takes a token under it, calls under it and ends it, the same whichever
  language the service is written in.

  Background:
    Given the installation's issuer signs tokens for the audience of the installation
    And "ada" is a member of the organization "acme"

  Scenario Outline: a handler reads the principal and the acting service in every language
    Given a service "orders" written in "<language>" that lists the installation's issuer
    And an authenticated route "GET /orders" of "orders"
    And "ada" has given the service "smith" a read-only leave with the reference "meeting-42"
    When "smith" sends a request to the route "GET /orders" with a token under the leave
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

  Scenario Outline: a route marked as refusing acting services refuses a token under a leave in every language
    Given a service "orders" written in "<language>" that lists the installation's issuer
    And an authenticated route "GET /orders/mine" of "orders" that refuses acting services
    And "ada" has given the service "smith" a read-only leave with the reference "meeting-42"
    When "smith" sends a request to the route "GET /orders/mine" with a token under the leave
    Then "smith" is refused
    And no handler runs

    Examples:
      | language   |
      | Scala      |
      | Java       |
      | Kotlin     |
      | Python     |
      | TypeScript |
      | Go         |
      | Rust       |

  Scenario Outline: a service asks for a leave, learns it was given and takes a token under it in every language
    Given a service "smith" written in "<language>" that declares that it acts for people
    When "smith" asks for a read-only leave with the reference "meeting-42"
    And "ada" gives the leave
    Then "smith" learns that the leave was given by "ada", and its bound
    And "smith" is given a token under the leave

    Examples:
      | language   |
      | Scala      |
      | Java       |
      | Kotlin     |
      | Python     |
      | TypeScript |
      | Go         |
      | Rust       |

  Scenario Outline: a service calls another service's route under a leave in every language
    Given a service "smith" written in "<language>" that declares that it acts for people
    And a service "orders" that lists the installation's issuer, with an authenticated route "GET /orders"
    And "ada" has given "smith" a read-only leave with the reference "meeting-42"
    When "smith" calls the route "GET /orders" of "orders" under the leave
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

  Scenario Outline: a service ends a leave in every language
    Given a service "smith" written in "<language>" that declares that it acts for people
    And "ada" has given "smith" a read-only leave with the reference "meeting-42"
    When "smith" ends the leave
    Then "smith" is refused a token under the leave

    Examples:
      | language   |
      | Scala      |
      | Java       |
      | Kotlin     |
      | Python     |
      | TypeScript |
      | Go         |
      | Rust       |

  Scenario Outline: a read-only leave opens a route marked as only reading in every language
    Given a service "orders" written in "<language>" that lists the installation's issuer
    And an authenticated route "POST /orders/search" of "orders" that is marked as only reading
    And an authenticated route "POST /orders" of "orders"
    And "ada" has given the service "smith" a read-only leave with the reference "meeting-42"
    When "smith" sends a request to each route with a token under the leave
    Then the handler of "POST /orders/search" is run
    And "smith" is refused the route "POST /orders", and the refusal says that the leave is read only

    Examples:
      | language   |
      | Scala      |
      | Java       |
      | Kotlin     |
      | Python     |
      | TypeScript |
      | Go         |
      | Rust       |

  Scenario Outline: a leave that allows changes opens a route marked as changing for a person in every language
    Given a service "core" written in "<language>" that lists the installation's issuer
    And an authenticated route "POST /changes" of "core" that is marked as changing for a person
    And an authenticated route "POST /settings" of "core"
    And "ada" has given the service "smith" a leave that allows changes at "core" with the reference "meeting-42"
    When "smith" sends a request to each route with a token under the leave
    Then the handler of "POST /changes" is run
    And "smith" is refused the route "POST /settings", and the refusal says that the route is not marked as changing for a person

    Examples:
      | language   |
      | Scala      |
      | Java       |
      | Kotlin     |
      | Python     |
      | TypeScript |
      | Go         |
      | Rust       |

  Scenario Outline: a handler reads that the leave allows changes in every language
    Given a service "core" written in "<language>" that lists the installation's issuer
    And an authenticated route "POST /changes" of "core" that is marked as changing for a person
    And "ada" has given the service "smith" a leave that allows changes at "core" with the reference "meeting-42"
    When "smith" sends a request to the route "POST /changes" with a token under the leave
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

  Scenario Outline: a service asks for a leave that allows changes at a named service and calls it under the leave in every language
    Given a service "smith" written in "<language>" that declares that it acts for people
    And a service "core" that lists the installation's issuer, with an authenticated route "POST /changes" that is marked as changing for a person
    When "smith" asks for a leave that allows changes at "core" with the reference "meeting-42"
    And "ada" gives the leave
    And "smith" calls the route "POST /changes" of "core" under the leave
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
