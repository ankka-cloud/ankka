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

  Scenario: changes under a leave are counted by named service, answered and refused apart
    Given a deployed service "core" in "shop" with an authenticated route "POST /changes" that is marked as changing for a person and an authenticated route "POST /settings"
    And "ada" has given "smith" a leave that allows changes at "core" of "shop" with the reference "meeting-43"
    And "smith" has sent "3" requests to the route "POST /changes" and "2" requests to the route "POST /settings" of "core" with a token under the leave with the reference "meeting-43"
    When "smith" reads the change counts of the leave with the reference "meeting-43"
    Then within "60" seconds the change counts show the service "core" of "shop" answered "3" times
    And the change counts show the service "core" of "shop" refused "2" times

  Scenario: the acting service and the person each read a leave's change counts, and nobody else does
    Given "ada" has given "smith" a leave that allows changes at "core" of "shop" with the reference "meeting-43"
    And "bob" is an owner of "acme"
    When "smith", "ada" and "bob" each read the change counts of the leave with the reference "meeting-43"
    Then "smith" and "ada" are shown the change counts
    And "bob" is given the same answer as for a leave that never existed

  Scenario: a leave's change counts are kept after the leave has ended
    Given a deployed service "core" in "shop" with an authenticated route "POST /changes" that is marked as changing for a person
    And "ada" has given "smith" a leave that allows changes at "core" of "shop" with the reference "meeting-43"
    And "smith" has sent "3" requests to the route "POST /changes" of "core" with a token under the leave with the reference "meeting-43"
    And "smith" has ended the leave with the reference "meeting-43"
    When "ada" reads the change counts of the leave with the reference "meeting-43"
    Then the change counts show the service "core" of "shop" answered "3" times

  Scenario: a request under a leave that allows changes to a route that only reads is counted as no change
    Given a deployed service "core" in "shop" with an authenticated route "GET /changes"
    And "ada" has given "smith" a leave that allows changes at "core" of "shop" with the reference "meeting-43"
    And "smith" has sent "3" requests to the route "GET /changes" of "core" with a token under the leave with the reference "meeting-43"
    When "60" seconds have passed
    Then the change counts of the leave with the reference "meeting-43" show nothing

  Scenario: an event recorded by a handler run under a leave that allows changes is attributed to the person, the acting service and the reference
    Given a deployed service "core" in "shop" with an authenticated route "POST /changes" that is marked as changing for a person and whose handler records an event
    And "ada" has given "smith" a leave that allows changes at "core" of "shop" with the reference "meeting-43"
    When "smith" sends a request to the route "POST /changes" of "core" with a token under the leave with the reference "meeting-43"
    Then the attribution of the event names "ada"
    And the attribution names the acting service "smith" of "meetings" and the reference "meeting-43"

  Scenario Outline: giving and ending a leave that allows changes are recorded with the services it names
    Given "smith" has asked for a leave that allows changes at "core" of "shop" with the reference "meeting-43"
    When "ada" <does>
    Then it is recorded that "ada" <did> for "smith" of "meetings" with the reference "meeting-43", and when
    And the record names the service "core" of "shop" and that the leave allows changes

    Examples:
      | does                             | did           |
      | gives the leave                  | gave a leave  |
      | gives the leave and then ends it | ended a leave |
