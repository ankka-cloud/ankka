Feature: Restoring a managed project database to a moment and switching a service to it
  An owner restores a project that has a database host of its own to a moment inside its retention
  window. The restore is a new database host beside the current one, made by the cloud provider
  from the cloud's backups and archive; the current one is not changed. The platform checks the
  restore and reports it per service, and a switch moves one service at a time, as for a project
  database in the cluster. A project on the shared database host is not restored on its own: the
  cloud restores a database host as a whole, so that restore is a platform administrator's, outside
  the platform.

  Background:
    Given an installation whose database backend is managed
    And a project "bank" that is backed up, on a database host of its own
    And a deployed service "wallet" in the project "bank" with a managed database
    And a deployed service "rewards" in the project "bank" with a managed database
    And an owner of the organization "bank" is in

  Scenario: a restore of a managed project database makes a new database host beside the current one and changes nothing in the current one
    When the owner restores "bank" to a moment inside its retention window
    Then the operator writes a database host request for "bank" with the purpose "restore", naming the database host of "bank" and that moment
    And a restore of "bank" is made on a database host beside the database host of "bank"
    And the project database of "bank" is unchanged

  Scenario Outline: a restore of a managed project database to a moment that cannot be restored to is refused with the moments that can
    When the owner restores "bank" to a moment <moment>
    Then the owner is refused
    And the refusal names the earliest and the latest moments the cloud provider reports "bank" can be restored to

    Examples:
      | moment                                  |
      | before its retention window             |
      | in the future                           |
      | before its database host was made       |

  Scenario: a completed restore of a managed project database reports the moment it reached and what each service's database holds
    Given a completed restore of "bank"
    When the owner reads the restore
    Then the restore reports the moment it reached
    And for each service of "bank" the restore reports that its database is present
    And for each service of "bank" the restore reports the number of rows in its journal, its states, its read positions and its timers
    And for each service of "bank" the restore reports the highest sequence number its journal holds

  Scenario: switching one service to a restore of a managed project database moves that service and no other, and is recorded
    Given a completed restore of "bank"
    When the owner switches "wallet" to the restore
    Then "wallet" is restarted onto the restore and holds what it held at the restore point
    And "rewards" is on the project database it was on, with no instance replaced
    And the audit of "bank" records who switched "wallet", when, and from and to which project database

  Scenario: a switched service is switched back to the managed project database it left, with every write that project database had
    Given "wallet" was switched to a restore of "bank"
    When the owner switches "wallet" back to the project database it left
    Then "wallet" holds every event it had recorded before the switch

  Scenario: a switched service is given a database credential for the restore and none it had before
    Given a completed restore of "bank" whose restore point is before the database credential of "wallet" was last issued
    When the owner switches "wallet" to the restore
    Then the operator writes a database credential request for "wallet" on the database host of the restore
    And the database credential "wallet" had at the restore point is refused by the restore

  Scenario Outline: a restore of a project on the shared database host is refused, and the refusal says who restores it and how the project restores itself
    Given a project "shop" that is backed up, on the shared database host
    And an owner of the organization "shop" is in
    When the owner asks to <act> "shop"
    Then the owner is refused
    And the refusal says that a platform administrator restores the shared database host, outside the platform
    And the refusal says that a project restores itself only on a database host of its own

    Examples:
      | act                         |
      | restore                     |
      | switch a service of         |

  Scenario: a database host every service has left is listed as left, and the platform never removes it
    Given every service of "bank" was switched to a restore of "bank"
    When the owner reads the status of the project "bank"
    Then the database host the services left is listed as left, with when each service left it
    And the cloud provider is not asked to remove it

  Scenario: an event published again after a restore of a managed project database carries the message id it carried before
    Given "wallet" published an event to a topic before the restore point
    And "wallet" was switched to a restore of "bank"
    When "wallet" publishes that event again
    Then the message carries the message id it carried before
    And an event "wallet" records after the switch carries a message id no message published before it carried
