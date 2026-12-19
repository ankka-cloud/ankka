Feature: What the documentation says about hosting
  How a service is hosted is the developer's choice among the hostings its language has. The
  documentation says once what each hosting is and cannot do, says which languages have which, and
  states a limit as a hosting's wherever the hosting is its cause.

  Scenario: the documentation says what a process and a module each cannot do, in one place
    When a reader looks up what a hosting cannot do in the documentation
    Then the documentation says what a service hosted as a process is and what it cannot do
    And the documentation says what a module is and what it cannot do
    And the documentation of each SDK refers to that page for what a hosting cannot do

  Scenario: the documentation says which hostings each language has
    When a reader looks up the hostings of a language in the documentation
    Then the documentation names, for each language a service is written in, the hostings it has
    And the documentation says a service written in "Rust" is hosted as a process or as a module

  Scenario: the documentation says which languages can be hosted as a module today
    When a reader looks up which languages have a module in the documentation
    Then the documentation says "Rust" is the one language with a module
    And the documentation does not say that any other language will have one

  Scenario: the documentation of the Rust SDK shows a service hosted as a process and as a module
    When a reader looks up how a service runs in the documentation of the SDK for "Rust"
    Then the documentation shows a service hosted as a process, with a sample taken from tested code
    And the documentation shows a service hosted as a module, with a sample taken from tested code
    And the documentation says which a service is when the developer names neither

  Scenario: the documentation's limitations name a hosting where the hosting is the cause
    When a reader looks up a hosting in the limitations of the documentation
    Then every limit that holds for any module is stated of a module and not of "Rust"
    And every limit that holds for any process is stated of a process and not of the languages hosted as one

  Scenario: a coding agent asked for a Rust service writes a process unless a module is asked for
    Given a coding agent holding the platform's skills
    When the coding agent is asked for a service written in "Rust"
    Then the skill it reads says a service is hosted as a process when no hosting is asked for
    And the skill it reads says what a module cannot do
