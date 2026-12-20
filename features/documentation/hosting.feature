Feature: What the documentation says about hosting
  How a service is hosted follows from the language it is written in. The documentation says once
  what a process is and cannot do, says which languages have which hosting, and states a limit as
  a hosting's wherever the hosting is its cause.

  Scenario: the documentation says what a process cannot do, in one place
    When a reader looks up what a hosting cannot do in the documentation
    Then the documentation says what a service hosted as a process is and what it cannot do
    And the documentation of each SDK refers to that page for what a hosting cannot do

  Scenario: the documentation says which hostings each language has
    When a reader looks up the hostings of a language in the documentation
    Then the documentation names, for each language a service is written in, the hostings it has
    And the documentation says a service written in "Rust" is hosted as a process

  Scenario: the documentation of the Rust SDK shows a service hosted as a process
    When a reader looks up how a service runs in the documentation of the SDK for "Rust"
    Then the documentation shows a service hosted as a process, with a sample taken from tested code

  Scenario: the documentation's limitations name a hosting where the hosting is the cause
    When a reader looks up a hosting in the limitations of the documentation
    Then every limit that holds for any process is stated of a process and not of the languages hosted as one

  Scenario: a coding agent asked for a Rust service writes a process
    Given a coding agent holding the platform's skills
    When the coding agent is asked for a service written in "Rust"
    Then the skill it reads says a service written in "Rust" is hosted as a process
