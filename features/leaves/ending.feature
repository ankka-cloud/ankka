Feature: A leave ends
  A leave is ended by the service it was given to, by the person who gave it, by its bound, with
  its service, or by a refusal of acting for people. However it ended, no new token is issued
  under it and a token already issued stops being admitted within the token's own life. An ended
  leave is kept, with how it ended and when.

  Background:
    Given an organization "acme" with the project "meetings", in which the service "smith" is deployed
    And "smith" declares that it acts for people
    And "ada" is a member of "acme"
    And "ada" has given "smith" a read-only leave with the reference "meeting-42"

  Scenario: a service ends a leave and is refused a new token under it
    When "smith" ends the leave
    Then "smith" is refused a token under the leave
    And no token is issued

  Scenario: a token issued before its leave ended is refused once its own life is over
    Given "smith" has taken a token under the leave
    And "smith" has ended the leave
    When "5" minutes have passed since the token was issued
    Then a request to the control plane with the token is challenged
    And a request to an authenticated route with the token is challenged

  Scenario: a person lists the leaves they have given
    When "ada" lists the leaves she has given
    Then "ada" is shown the leave given to "smith" of "meetings", read only, with the reference "meeting-42", when it was given and its bound

  Scenario: a person ends a leave they gave
    When "ada" ends the leave
    Then "smith" is refused a token under the leave
    And "ada" is shown the leave as ended by the person

  Scenario: a person cannot list or end another person's leaves
    Given "bob" is a member of "acme"
    When "bob" lists the leaves he has given
    Then "bob" is shown no leave
    And "bob" ending the leave "ada" gave is given the same answer as for a leave that never existed

  Scenario: a leave ends by itself at its bound
    Given the bound of the leave is "8" hours after it was given
    When "8" hours have passed since the leave was given
    Then "smith" is refused a token under the leave
    And "ada" is shown the leave as ended at its bound

  Scenario: a leave ends when its service is deleted
    When a member deletes the service "smith"
    Then "ada" is shown the leave as ended with its service
    And a service "smith" applied again holds no leave

  Scenario: a leave ends when its service no longer declares that it acts for people
    When a member applies a descriptor for "smith" that does not declare that it acts for people
    Then "smith" is refused a token under the leave
    And "ada" is shown the leave as ended with its service

  Scenario: an ended leave is kept, with who ended it and when
    Given "smith" has ended the leave
    When "ada" lists the leaves she has given
    Then "ada" is shown the leave as ended by the service, and when

  Scenario: a service is told why a leave ended when it asks for a token under it
    Given "ada" has ended the leave
    When "smith" asks for a token under the leave
    Then "smith" is refused
    And the refusal says that the leave was ended by the person
