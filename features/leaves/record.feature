Feature: What was done under a leave is on the record
  The control plane counts the reads made under each leave by what was read, answered and refused
  apart, and the acting service and the person can each read the counts. Giving, declining and
  ending a leave are recorded, and an actor that acted under a leave is shown with the acting
  service and the leave's reference.

  Background:
    Given an organization "acme" with the projects "shop" and "meetings"
    And an organization "initech" with the project "office"
    And a deployed service "smith" in "meetings" that declares that it acts for people
    And "ada" is a member of "acme" and not of "initech"
    And "ada" has given "smith" a read-only leave with the reference "meeting-42"

  Scenario: reads under a leave are counted by what was read, answered and refused apart
    Given "smith" has asked for the project "shop" "3" times and for the project "office" "2" times with a token under the leave
    When "smith" reads the read counts of the leave
    Then within "10" seconds the read counts show the project "shop" answered "3" times
    And the read counts show the project "office" refused "2" times

  Scenario: the acting service and the person each read a leave's counts, and nobody else does
    Given "bob" is an owner of "acme"
    When "smith", "ada" and "bob" each read the read counts of the leave
    Then "smith" and "ada" are shown the read counts
    And "bob" is given the same answer as for a leave that never existed

  Scenario: a read made with the person's own token is counted under no leave
    Given the read counts of the leave show nothing
    When "ada" asks for the project "shop" with her own token
    Then the read counts of the leave show nothing

  Scenario: a leave's counts are kept after the leave has ended
    Given "smith" has asked for the project "shop" "3" times with a token under the leave
    And "smith" has ended the leave
    When "ada" reads the read counts of the leave
    Then the read counts show the project "shop" answered "3" times

  Scenario Outline: giving, declining and ending a leave are recorded with the person, the service and the reference
    Given "smith" has asked for a read-only leave with the reference "meeting-43"
    When "ada" <does>
    Then it is recorded that "ada" <did> for "smith" of "meetings" with the reference "meeting-43", and when

    Examples:
      | does                                 | did                 |
      | gives the leave                      | gave a leave        |
      | declines the leave                   | declined a leave    |
      | gives the leave and then ends it     | ended a leave       |

  Scenario: an actor that acted under a leave is shown with the acting service and the reference
    Given a line of history whose actor is "ada", acting under a leave given to "smith" of "meetings" with the reference "meeting-42"
    When a member reads the history
    Then the line of history shows "ada", the acting service "smith" of "meetings" and the reference "meeting-42"
