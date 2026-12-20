Feature: A restore of a managed project database is rehearsed, and its database host is removed
  Any member rehearses a restore of a project that has a database host of its own, once a day, since
  each rehearsal's database host is billed; an owner rehearses as often as they ask. The cloud
  provider makes a database host for the rehearsal, the platform checks it as a restore is checked
  and times it, and the cloud provider removes that database host, when the rehearsal ends or when
  its time to live passes. It is the one thing a cloud provider removes: a project's database host,
  a restore and a database host every service has left are never removed by the platform.

  Background:
    Given an installation whose database backend is managed
    And a project "bank" that is backed up, on a database host of its own
    And a member of the organization "bank" is in

  Scenario: a rehearsal of a managed project database restores into a database host of its own, checks it, times it and removes it
    When the member rehearses a restore of "bank" to a moment
    Then the operator writes a database host request for "bank" with the purpose "rehearsal"
    And no service is switched to the database host made for the rehearsal
    And it is checked as a restore is checked
    And the rehearsal records how long it took
    And the cloud provider then removes the database host made for the rehearsal

  Scenario: a rehearsal of a managed project database changes nothing of the project's services, database host or backups
    Given a deployed service "wallet" in the project "bank" with a managed database
    When the member rehearses a restore of "bank" to a moment
    Then no instance of "wallet" is replaced
    And the project database of "bank" is unchanged
    And the status of the project "bank" says of its backups what it said before

  Scenario: a member who is not an owner rehearses a managed project database once a day, and an owner as they ask
    Given the member has rehearsed a restore of "bank" today
    When the member rehearses a restore of "bank" again
    Then the member is refused
    And the refusal says when the member may ask for the next
    And an owner is not refused a rehearsal of "bank"

  Scenario: a database host made for a rehearsal that was not removed is removed when its time to live passes
    Given a rehearsal of "bank" whose database host was not removed when the rehearsal ended
    When the time to live of that database host passes
    Then the cloud provider removes it

  Scenario Outline: the cloud provider removes a database host made for a rehearsal and no other
    Given a database host request for "bank" with the purpose "<purpose>" that asks for its removal
    When the cloud provider reads the database host request
    Then the cloud provider <does>

    Examples:
      | purpose   | does                                                              |
      | rehearsal | removes the database host                                         |
      | project   | removes nothing, and the fulfilment says it removes only a rehearsal's |
      | restore   | removes nothing, and the fulfilment says it removes only a rehearsal's |
      | shared    | removes nothing, and the fulfilment says it removes only a rehearsal's |

  Scenario: a rehearsal of a project on the shared database host is refused as its restore is
    Given a project "shop" that is backed up, on the shared database host
    When a member of the organization "shop" rehearses a restore of "shop" to a moment
    Then the member is refused
    And the refusal says that a project restores itself only on a database host of its own
