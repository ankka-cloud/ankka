Feature: Starting a service in another language from the template
  A developer starts a service in Java, Kotlin, Python, TypeScript, Rust or Go from the template the
  platform gives,
  and has a service that passes its tests and runs on their machine beside the platform's own
  program of the same version as the template, with nothing written by hand. A service in Python,
  TypeScript, Rust or Go starts as a process.

  Scenario Outline: a service started from the template passes its tests with none left out
    Given a developer with nothing written
    When the developer starts a service "shop" written in "<language>" from the template
    Then every test of "shop" passes and none is left out
    And the SDK "shop" is built with is at the template's version

    Examples:
      | language   |
      | Python     |
      | TypeScript |
      | Rust       |
      | Java       |
      | Kotlin     |
      | Go         |

  Scenario Outline: a service started from the template runs beside the platform's own program of the template's version
    Given a service "shop" written in "<language>" started from the template
    When the developer runs "shop" on their own machine
    Then "shop" runs with the platform's own program at the template's version
    And a command sent to an entity of "shop" is answered

    Examples:
      | language   |
      | Python     |
      | TypeScript |
      | Rust       |
      | Go         |

  Scenario: a service started in Rust with no hosting named is hosted as a process
    Given a developer with nothing written
    When the developer starts a service "shop" written in "Rust" from the template, naming no hosting
    Then the descriptor of "shop" has the hosting "process"
    And "shop" builds one executable


  Scenario Outline: starting a service with a hosting its language does not have is refused, naming the hostings it has
    Given a developer with nothing written
    When the developer starts a service "shop" written in "<language>" from the template with the hosting "<hosting>"
    Then the developer is refused
    And the refusal names the hostings a service written in "<language>" has
    And nothing is written

    Examples:
      | language   | hosting  |
      | Python     | embedded |
      | Rust       | embedded |
      | Rust       | wasm     |
      | Scala      | process  |
