Feature: A service takes a token under a leave and reads the control plane as the person
  The service a leave was given to takes a token under it whenever it needs one, as itself and
  with nothing of the person's. The token names the person and the acting service. The control
  plane admits it wherever it admits the person's own token, with what the person may do at that
  request, narrowed by the leave.

  Background:
    Given an organization "acme" with the projects "shop" and "meetings"
    And an organization "globex" with the project "lab"
    And an organization "initech" with the project "office"
    And a deployed service "smith" in "meetings" that declares that it acts for people
    And "ada" is a member of "acme" and of "globex", and not of "initech"
    And "ada" has given "smith" a read-only leave with the reference "meeting-42" that reaches all her organizations

  Scenario: a service takes a token under a leave as itself, with nothing of the person's
    When "smith" asks for a token under the leave, proving only its workload identity
    Then "smith" is given a token under the leave
    And "smith" holds no sign-in, no token and no secret of "ada"

  Scenario: a token under a leave names the person as its subject and the acting service
    When "smith" takes a token under the leave
    Then the subject of the token is "ada"
    And the token names "smith" of "meetings" as the acting service
    And the token carries the reference "meeting-42" and that the leave is read only

  Scenario: a service with a read-only leave lists the projects the person may read
    When "smith" lists the projects with a token under the leave
    Then "smith" is shown the projects "shop", "meetings" and "lab"
    And "smith" is shown nothing of "initech"

  Scenario: a service with a read-only leave is told there is no such project for one the person may not read
    When "smith" asks for the project "office" with a token under the leave
    Then "smith" is given the same answer as for a project that never existed

  Scenario Outline: a token under a read-only leave is refused on every route of the control plane that changes anything
    When "smith" <changes> with a token under the leave
    Then "smith" is refused
    And the refusal says that the leave is read only
    And <outcome>

    Examples:
      | changes                                                | outcome                                 |
      | creates the project "store" in "acme"                  | "acme" has no project "store"           |
      | applies a descriptor for the service "orders" in "shop" | "shop" has no service "orders"          |
      | pauses the service "smith"                             | the service "smith" is not paused       |
      | invites "carol@example.com" into "acme"                | the members of "acme" are unchanged     |

  Scenario: a leave for named organizations opens nothing of the person's other organizations
    Given "ada" has given "smith" a read-only leave with the reference "meeting-43" that reaches the organization "acme"
    When "smith" lists the projects with a token under the leave with the reference "meeting-43"
    Then "smith" is shown the projects "shop" and "meetings"
    And "smith" is shown nothing of "globex"

  Scenario: a person removed from an organization is refused there on the acting service's next read
    Given "smith" has been shown the project "lab" with a token under the leave
    And an owner of "globex" removes "ada"
    When "smith" asks for the project "lab" with a token under the leave
    Then "smith" is given the same answer as for a project that never existed

  Scenario: a token under a platform administrator's leave reaches only the organizations they are a member of
    Given "root" is a platform administrator and a member of "acme" only
    And "root" has given "smith" a read-only leave with the reference "meeting-44" that reaches all their organizations
    When "smith" lists the organizations with a token under the leave with the reference "meeting-44"
    Then "smith" is shown "acme"
    And "smith" is shown nothing of "globex" or of "initech"

  Scenario Outline: a service with no leave from a person obtains no token for them, whatever it presents
    Given "bob" has given "smith" no leave
    When "smith" asks for a token for "bob" and presents <what>
    Then "smith" is refused
    And no token is issued

    Examples:
      | what                                              |
      | nothing but its workload identity                 |
      | the leave "ada" gave it                           |
      | a token of "bob" that it was handed               |
      | the reference "meeting-42"                        |
      | a leave that "bob" gave it and that has ended     |

  Scenario: a service cannot take a token under a leave given to another service
    Given a deployed service "scribe" in "meetings" that declares that it acts for people
    When "scribe" asks for a token under the leave "ada" gave "smith"
    Then "scribe" is refused
    And no token is issued

  Scenario: a token under a leave opens nothing for a service it does not name
    Given a deployed service "scribe" in "meetings" that declares that it acts for people
    When "scribe" sends the control plane a token under the leave "ada" gave "smith"
    Then "scribe" is refused
    And no read is counted under the leave

  Scenario Outline: a token under a leave gives no leave, ends none and lists none
    When "smith" <does> with a token under the leave
    Then "smith" is refused

    Examples:
      | does                                         |
      | gives a leave as "ada"                       |
      | ends a leave "ada" gave                      |
      | lists the leaves "ada" has given             |
      | reads the read counts of a leave as "ada"    |

  Scenario: a token under a leave lives no longer than a person's own
    Given "smith" has taken a token under the leave
    When "5" minutes have passed since the token was issued
    Then a request to the control plane with the token is challenged
