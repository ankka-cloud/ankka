Feature: A member of named projects of an organization
  An owner makes a person a member of named projects of an organization and of no other. In those
  projects the person does what any member does; every other project reads to them as if it had
  never existed, and everything above a project is refused, as it is to a project token.

  Background:
    Given an organization "acme" whose owner is "ada"
    And "acme" has the projects "shop" and "lab"
    And the service "cart" is deployed in "shop" and the service "results" in "lab"

  Scenario: an owner invites a person as a member of named projects
    Given "ada" has invited "bob@example.com" into "acme" as a member of the project "shop"
    When "bob", whose verified email is "bob@example.com", lists the projects
    Then "bob" is shown the project "shop"
    And "bob" is shown nothing of "lab"

  Scenario Outline: a member of named projects does in them what any member does
    Given "bob" is a member of the project "shop" of "acme" and of no other
    When "bob" <acts>
    Then <outcome>

    Examples:
      | acts                                                    | outcome                              |
      | asks for the service "cart" of the project "shop"       | "bob" is shown the service "cart"    |
      | applies a descriptor for the service "orders" in "shop" | the service "orders" is applied      |
      | pauses the service "cart"                               | the service "cart" is paused         |
      | reads the history of the service "cart"                 | "bob" is shown the history of "cart" |

  Scenario Outline: a member of named projects is told there is no such project for any other project of the organization
    Given "bob" is a member of the project "shop" of "acme" and of no other
    When "bob" <acts>
    Then "bob" is given the same answer as for a project that never existed
    And <outcome>

    Examples:
      | acts                                                    | outcome                           |
      | asks for the project "lab"                              | "bob" is shown nothing of "lab"   |
      | applies a descriptor for the service "orders" in "lab"  | "lab" has no service "orders"     |
      | pauses the service "results"                            | the service "results" is not paused |

  Scenario Outline: a member of named projects is refused the organization's members, tokens, settings and the making of a project
    Given "bob" is a member of the project "shop" of "acme" and of no other
    When "bob" <acts>
    Then "bob" is refused

    Examples:
      | acts                                     |
      | lists the members of "acme"              |
      | invites "carol@example.com" into "acme"  |
      | lists the deploy tokens of "acme"        |
      | renames "acme"                           |
      | creates the project "store" in "acme"    |
      | makes a grant in the project "shop"      |

  Scenario: an owner limits a member to named projects and widens them again
    Given "bob" is a member of "acme"
    When "ada" limits "bob" to the project "shop"
    Then "bob" asking for the project "lab" is given the same answer as for a project that never existed
    And once "ada" removes the limit, "bob" is shown the project "lab"

  Scenario: an owner cannot be limited to named projects
    Given "carol" is an owner of "acme"
    When "ada" limits "carol" to the project "shop"
    Then the change is refused
    And the refusal says that an owner is a member of every project
    And "carol" is still an owner of "acme"

  Scenario: a deleted project is taken out of every member's named projects
    Given "acme" has the project "store", which has no services
    And "bob" is a member of the projects "shop" and "store" of "acme" and of no other
    When "ada" deletes the project "store"
    Then the members of "acme" show "bob" as a member of the project "shop" and of no other

  Scenario: the members of an organization are listed with the projects each is limited to
    Given "bob" is a member of the project "shop" of "acme" and of no other
    And "dan" is a member of "acme"
    When "ada" lists the members of "acme"
    Then "ada" is shown "bob" as a member of the project "shop"
    And "ada" is shown "dan" as a member of every project

  Scenario: a token under the leave of a member of named projects reads those projects and no other
    Given "bob" is a member of the project "shop" of "acme" and of no other
    And a deployed service "smith" that declares that it acts for people
    And "bob" has given "smith" a read-only leave with the reference "meeting-42"
    When "smith" lists the projects with a token under the leave
    Then "smith" is shown the project "shop"
    And "smith" is shown nothing of "lab"
