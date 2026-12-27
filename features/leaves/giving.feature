Feature: A person gives a service leave to act as them
  A service that acts for people asks the control plane for a leave: what it allows, where it
  reaches, a reference of the service's own and how long. The person, signed in, is shown what is
  asked and gives it or declines. The service learns the outcome. Nothing else about the person
  changes.

  Background:
    Given an organization "acme" with the project "meetings", in which the service "smith" is deployed
    And "smith" declares that it acts for people
    And "ada" is a member of "acme"

  Scenario: a service asks for a leave and is given an address and a code for the person
    When "smith" asks for a read-only leave with the reference "meeting-42"
    Then "smith" is given an address and a code for the person
    And "smith" is told until when the leave request stays open

  Scenario: a person who opens the address is shown the service, what it may do, where, for what and until when
    Given "smith" has asked for a read-only leave with the reference "meeting-42" that reaches the organization "acme"
    When "ada", who is signed in, opens the address of the leave request
    Then "ada" is shown the service "smith" of the project "meetings"
    And "ada" is shown that the leave is read only, reaches the organization "acme", is for "meeting-42", and until when it lasts

  Scenario: a person who is not signed in signs in before they are shown what is asked
    Given "smith" has asked for a read-only leave with the reference "meeting-42"
    When a person who is not signed in opens the address of the leave request
    Then the person is sent to the installation's issuer to sign in
    And once signed in the person is shown what is asked

  Scenario: a person gives the leave and the service learns who gave it
    Given "smith" has asked for a read-only leave with the reference "meeting-42"
    When "ada" gives the leave
    Then "smith" learns that the leave was given by "ada", and its bound
    And "ada" has given "smith" a leave with the reference "meeting-42"

  Scenario: a person declines and the service learns that it was declined
    Given "smith" has asked for a read-only leave with the reference "meeting-42"
    When "ada" declines the leave
    Then "smith" learns that the leave request was declined
    And "ada" has given "smith" no leave

  Scenario: a leave request nobody answers lapses
    Given "smith" has asked for a read-only leave with the reference "meeting-42"
    When "10" minutes have passed and nobody has answered the leave request
    Then "smith" learns that the leave request lapsed
    And a person who opens the address of the leave request is told it is no longer open

  Scenario: giving a leave claims no invitation and makes no one a member
    Given an owner of the organization "globex" has invited "ada@example.com" into "globex" as a member
    And "smith" has asked for a read-only leave with the reference "meeting-42"
    When "ada", whose verified email is "ada@example.com", gives the leave
    Then the members of "globex" show the invitation for "ada@example.com" as pending
    And the members of "acme" are unchanged

  Scenario: a leave asked for longer than the installation's bound is refused, naming the bound
    Given the installation's bound on a leave is "8" hours
    When "smith" asks for a read-only leave that lasts "12" hours
    Then "smith" is refused
    And the refusal names the bound of "8" hours

  Scenario: a leave asked for without a length lasts as long as the installation allows
    Given the installation's bound on a leave is "8" hours
    And "smith" has asked for a read-only leave and stated no length
    When "ada" gives the leave
    Then the leave ends by itself "8" hours after it was given

  Scenario: a leave that allows changes and names no service cannot be asked for
    When "smith" asks for a leave that allows changes and names no service
    Then "smith" is refused
    And the refusal says that a leave that allows changes names the services it allows them at

  Scenario Outline: a deploy token or a registered machine cannot give a leave
    Given "smith" has asked for a read-only leave with the reference "meeting-42"
    When <who> gives the leave
    Then the leave is not given
    And the leave request is still open

    Examples:
      | who                                     |
      | a machine with a deploy token of "acme" |
      | a registered machine of "acme"          |

  Scenario: a service that does not declare that it acts for people cannot ask for a leave
    Given a deployed service "cart" in "meetings" that does not declare that it acts for people
    When "cart" asks for a read-only leave with the reference "meeting-42"
    Then "cart" is refused
    And the refusal says that "cart" does not declare that it acts for people

  Scenario: a person cannot give a leave to a service of an organization they are not a member of
    Given "mallory" is signed in and is not a member of "acme"
    And "smith" has asked for a read-only leave with the reference "meeting-42"
    When "mallory" opens the address of the leave request
    Then "mallory" is told the leave request is not open to them and is shown nothing of it
    And the leave request is still open

  Scenario: a member of named projects cannot give a leave to a service of another project
    Given "bob" is a member of "acme" limited to the project "shop"
    And "smith" has asked for a read-only leave with the reference "meeting-42"
    When "bob" opens the address of the leave request
    Then "bob" is told the leave request is not open to them and is shown nothing of it
    And the leave request is still open

  Scenario: a person gives a leave to a service the installation names as its own, whatever organization it is in
    Given the installation names "smith" of "meetings" as the installation's own service
    And "erin" is signed in and is not a member of "acme"
    And "smith" has asked for a read-only leave with the reference "meeting-42"
    When "erin" gives the leave
    Then "smith" learns that the leave was given by "erin", and its bound

  Scenario: a person with only the link and the code gives the leave in a browser on any machine
    Given "smith" has asked for a read-only leave with the reference "meeting-42"
    And "ada" has been shown the address "smith" answers at and the code
    When "ada" opens that address in a browser on another machine, enters the code and gives the leave
    Then "smith" learns that the leave was given by "ada", and its bound

  Scenario: a person gives the leave from the command line with the code
    Given "smith" has asked for a read-only leave with the reference "meeting-42"
    And "ada" is signed in on the command line
    When "ada" gives the leave from the command line with the code
    Then "ada" is shown what is asked before she confirms
    And "smith" learns that the leave was given by "ada", and its bound

  Scenario: an installation without a console gives a service a code and no address
    Given the installation has no console
    When "smith" asks for a read-only leave with the reference "meeting-42"
    Then "smith" is given a code for the person and no address

  Scenario: a code that names no leave request is answered as a code never issued
    Given "smith" has asked for a read-only leave with the reference "meeting-42"
    And "ada" has declined the leave
    When "ada" enters the code again
    Then "ada" is given the same answer as for a code that was never issued

  Scenario: a code is good for one answer and no more
    Given "smith" has asked for a read-only leave with the reference "meeting-42"
    And "ada" has given the leave
    When "bob", who is signed in, enters the code
    Then "bob" is given the same answer as for a code that was never issued
    And "bob" has given "smith" no leave

  Scenario: guessing codes is slowed for each client address
    When one client address enters more codes in a minute than the request limit allows
    Then the next code from that client address is refused as over the request limit
    And a code entered from another client address is answered

  Scenario: a person shown a leave request that allows changes is shown that it allows changes and each service it names
    Given a deployed service "core" in the project "instance" of "acme"
    And "smith" has asked for a leave that allows changes at "core" of "instance" with the reference "meeting-42"
    When "ada", who is signed in, opens the address of the leave request
    Then "ada" is shown the service "smith" of the project "meetings"
    And "ada" is shown that the leave allows changes, at the service "core" of the project "instance", is for "meeting-42", and until when it lasts
    And "ada" is not shown that the leave is read only

  Scenario: a person giving a leave that allows changes from the command line is shown that it allows changes and each service it names before they confirm
    Given "smith" has asked for a leave that allows changes at "core" of "instance" with the reference "meeting-42"
    And "ada" is signed in on the command line
    When "ada" gives the leave from the command line with the code
    Then "ada" is shown that the leave allows changes, at the service "core" of the project "instance", before she confirms
    And "smith" learns that the leave was given by "ada", and its bound

  Scenario: the service learns that a leave that allows changes was given, by whom, and its bound
    Given "smith" has asked for a leave that allows changes at "core" of "instance" with the reference "meeting-42"
    When "ada" gives the leave
    Then "smith" learns that the leave was given by "ada", and its bound
    And "smith" learns that the leave allows changes at "core" of "instance"
