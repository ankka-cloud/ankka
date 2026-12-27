Feature: A service declares that it acts for people, and the capability can be refused
  A service says in its descriptor that it acts for people, and nothing is made by hand for it.
  An installation can refuse acting for people altogether, and an owner can refuse it for their
  organization: nothing of that organization is then opened by a token under a leave.

  Background:
    Given an organization "acme" with the project "meetings"
    And an organization "globex" with the project "lab", in which the service "results" is deployed
    And "ada" is a member of "acme" and of "globex"

  Scenario: a service whose descriptor declares that it acts for people may ask for a leave with nothing made by hand
    When a member applies a descriptor for the service "smith" in "meetings" that declares that it acts for people
    Then "smith" asking for a read-only leave is given an address and a code for the person
    And nothing was made in the installation's issuer by a person

  Scenario: the report of a service says that it acts for people
    Given a deployed service "smith" in "meetings" that declares that it acts for people
    When a member reads the report of "smith"
    Then the report says that "smith" acts for people

  Scenario: an installation that refuses acting for people refuses a descriptor that declares it, naming the setting
    Given the installation refuses acting for people
    When a member applies a descriptor for the service "smith" in "meetings" that declares that it acts for people
    Then the member is refused
    And the refusal names the installation's setting
    And "meetings" has no service "smith"

  Scenario: an installation that comes to refuse acting for people ends every leave
    Given a deployed service "smith" in "meetings" that declares that it acts for people
    And "ada" has given "smith" a read-only leave with the reference "meeting-42"
    When the installation comes to refuse acting for people
    Then "smith" is refused a token under the leave
    And "ada" is shown the leave as ended by a refusal of acting for people

  Scenario: an organization that refuses acting for people is opened by no token under a leave
    Given a deployed service "smith" in "meetings" that declares that it acts for people
    And "ada" has given "smith" a read-only leave with the reference "meeting-42" that reaches all her organizations
    And an owner of "globex" has refused acting for people for "globex"
    When "smith" asks for the project "lab" with a token under the leave
    Then "smith" is refused
    And the refusal says that "globex" refuses acting for people
    And "smith" is shown the project "meetings" with the same token

  Scenario: a service of an organization that refuses acting for people is refused a route to a token under a leave within "120" seconds
    Given a deployed service "smith" in "meetings" that declares that it acts for people
    And "ada" has given "smith" a read-only leave with the reference "meeting-42" that reaches all her organizations
    And "results" lists the installation's issuer and has an authenticated route "GET /results"
    And "smith" has been served the route "GET /results" with a token under the leave
    When an owner of "globex" refuses acting for people for "globex"
    Then within "120" seconds "smith" is refused the route "GET /results" with a token under the leave
    And no instance of "results" is restarted
    And a request from "ada" to the route "GET /results" with her own token is served

  Scenario: a service of an organization that refuses acting for people cannot ask for a leave
    Given a deployed service "scribe" in "lab" that declares that it acts for people
    And an owner of "globex" has refused acting for people for "globex"
    When "scribe" asks for a read-only leave with the reference "meeting-42"
    Then "scribe" is refused
    And the refusal says that "globex" refuses acting for people

  Scenario: the leaves of an organization's own services end when it comes to refuse acting for people
    Given a deployed service "scribe" in "lab" that declares that it acts for people
    And "ada" has given "scribe" a read-only leave with the reference "meeting-42" that reaches all her organizations
    When an owner of "globex" refuses acting for people for "globex"
    Then "scribe" is refused a new token under the leave
    And the refusal says that the leave was ended by a refusal of acting for people
    And when an owner of "globex" admits acting for people again, the leave is still ended

  Scenario: only an owner changes whether their organization admits acting for people
    Given "bob" is a member of "globex" and not an owner
    When "bob" refuses acting for people for "globex"
    Then "bob" is refused
    And "globex" still admits acting for people
    And when an owner refuses it, the history of "globex" shows who refused acting for people and when

  Scenario: an installation that refuses leaves that allow changes refuses a request for one and still gives a read-only leave
    Given a deployed service "smith" in "meetings" that declares that it acts for people
    And the installation refuses leaves that allow changes
    When "smith" asks for a leave that allows changes at "results" of "lab" with the reference "meeting-42"
    Then "smith" is refused
    And the refusal names the installation's setting
    And "smith" asking for a read-only leave is given an address and a code for the person

  Scenario: an installation that comes to refuse leaves that allow changes ends every one and no read-only leave
    Given a deployed service "smith" in "meetings" that declares that it acts for people
    And "ada" has given "smith" a read-only leave with the reference "meeting-42"
    And "ada" has given "smith" a leave that allows changes at "results" of "lab" with the reference "meeting-43"
    When the installation comes to refuse leaves that allow changes
    Then "ada" is shown the leave with the reference "meeting-43" as ended by a refusal of leaves that allow changes
    And "smith" is given a token under the leave with the reference "meeting-42"

  Scenario: a service of an organization that refuses leaves that allow changes cannot ask for one and still asks for a read-only leave
    Given a deployed service "scribe" in "lab" that declares that it acts for people
    And an owner of "globex" has refused leaves that allow changes for "globex"
    When "scribe" asks for a leave that allows changes at "results" of "lab" with the reference "meeting-42"
    Then "scribe" is refused
    And the refusal says that "globex" refuses leaves that allow changes
    And "scribe" asking for a read-only leave is given an address and a code for the person

  Scenario: a service of an organization that refuses leaves that allow changes is opened by none within "120" seconds, and still by a read-only leave
    Given a deployed service "smith" in "meetings" that declares that it acts for people
    And "results" lists the installation's issuer and has an authenticated route "POST /results" that is marked as changing for a person and an authenticated route "GET /results"
    And "ada" has given "smith" a leave that allows changes at "results" of "lab" with the reference "meeting-43"
    And "ada" has given "smith" a read-only leave with the reference "meeting-42" that reaches all her organizations
    And "smith" has been served the route "POST /results" with a token under the leave with the reference "meeting-43"
    When an owner of "globex" refuses leaves that allow changes for "globex"
    Then within "120" seconds "smith" is refused every route of "results" with a token under the leave with the reference "meeting-43"
    And no instance of "results" is restarted
    And "smith" is served the route "GET /results" with a token under the leave with the reference "meeting-42"

  Scenario: the leaves that allow changes held by an organization's own services end when it comes to refuse them
    Given a deployed service "scribe" in "lab" that declares that it acts for people
    And "ada" has given "scribe" a leave that allows changes at "results" of "lab" with the reference "meeting-43"
    And "ada" has given "scribe" a read-only leave with the reference "meeting-42"
    When an owner of "globex" refuses leaves that allow changes for "globex"
    Then "scribe" is refused a new token under the leave with the reference "meeting-43"
    And the refusal says that the leave was ended by a refusal of leaves that allow changes
    And "scribe" is given a token under the leave with the reference "meeting-42"

  Scenario: only an owner changes whether their organization admits leaves that allow changes
    Given "bob" is a member of "globex" and not an owner
    When "bob" refuses leaves that allow changes for "globex"
    Then "bob" is refused
    And "globex" still admits leaves that allow changes
    And when an owner refuses them, the history of "globex" shows who refused leaves that allow changes and when

  Scenario: an organization that refuses acting for people is opened by no leave that allows changes
    Given a deployed service "smith" in "meetings" that declares that it acts for people
    And "results" lists the installation's issuer and has an authenticated route "POST /results" that is marked as changing for a person
    And "ada" has given "smith" a leave that allows changes at "results" of "lab" with the reference "meeting-43"
    And "globex" admits leaves that allow changes
    When an owner of "globex" refuses acting for people for "globex"
    Then within "120" seconds "smith" is refused the route "POST /results" with a token under the leave with the reference "meeting-43"
    And the refusal says that "globex" refuses acting for people
