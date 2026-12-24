Feature: Asking whether a person may read a project
  Someone who may read a project asks the control plane whether a named person may read it too,
  and is answered yes or no. Nothing is read for that person, and the question says nothing of a
  project the asker may not read.

  Background:
    Given an organization "acme" whose owner is "ada"
    And "acme" has the projects "shop" and "lab"
    And an organization "initech" with the project "office", of which "ada" is not a member

  Scenario: a member asks whether another person may read a project and is told that they may
    Given "bob" is a member of "acme"
    When "ada" asks whether "bob" may read the project "shop"
    Then "ada" is told that "bob" may read the project "shop"

  Scenario: a member is told that a person who is not a member may not read the project
    Given "mallory" is not a member of "acme"
    When "ada" asks whether "mallory" may read the project "shop"
    Then "ada" is told that "mallory" may not read the project "shop"

  Scenario: a member is told that a member limited to other projects may not read the project
    Given "bob" is a member of the project "lab" of "acme" and of no other
    When "ada" asks whether "bob" may read the project "shop"
    Then "ada" is told that "bob" may not read the project "shop"

  Scenario: asking about a project the asker may not read is answered as for a project that never existed
    Given "erin" is a member of "initech"
    When "ada" asks whether "erin" may read the project "office"
    Then "ada" is given the same answer as for a project that never existed

  Scenario: an acting service asks under a leave whether another person may read a project
    Given "bob" is a member of "acme"
    And a deployed service "smith" that declares that it acts for people
    And "ada" has given "smith" a read-only leave with the reference "meeting-42"
    When "smith" asks whether "bob" may read the project "shop" with a token under the leave
    Then "smith" is told that "bob" may read the project "shop"

  Scenario: asking whether a person may read makes no reading for them
    Given "bob" is a member of "acme"
    And "bob" has given the service "smith" a read-only leave with the reference "meeting-43"
    When "ada" asks whether "bob" may read the project "shop"
    Then the read counts of the leave "bob" gave show nothing
    And nothing is recorded as done by "bob"
