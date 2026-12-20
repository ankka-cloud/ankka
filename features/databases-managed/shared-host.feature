Feature: A platform administrator restores the shared database host for every project on it
  The cloud restores a database host as a whole, so the shared database host is restored by a
  platform administrator and by nobody else. The restore is a new database host beside the shared
  one, checked and reported for every project on it. The platform administrator switches every
  project on the shared database host to it together, and back the same way; each service is given
  a database credential for the database host it moves to, and each project begins a line of
  history. A project with a database host of its own is not touched.

  Background:
    Given an installation whose database backend is managed
    And a deployed service "cart" in the project "shop" with a managed database on the shared database host
    And a deployed service "lobby" in the project "games" with a managed database on the shared database host
    And a deployed service "ledger" in the project "bank" with a managed database on a database host of its own
    And a platform administrator is in

  Scenario: a platform administrator restores the shared database host beside it and changes nothing in it
    When the platform administrator restores the shared database host to a moment inside its retention window
    Then the operator writes a database host request with the purpose "restore", naming the shared database host and that moment
    And the shared database host is unchanged
    And no instance of "cart" or of "lobby" is replaced

  Scenario: a restore of the shared database host reports what each project's services hold
    Given a completed restore of the shared database host
    When the platform administrator reads the restore
    Then the restore reports the moment it reached
    And for each service of "shop" and of "games" the restore reports that its database is present and the number of rows in its journal

  Scenario: switching the shared database host moves every project on it together, and each begins a line of history
    Given a completed restore of the shared database host
    When the platform administrator switches the shared database host to the restore
    Then "cart" and "lobby" are restarted onto the restore and hold what they held at the restore point
    And each of "cart" and "lobby" is given a database credential for the restore, and the one it had at the restore point is refused
    And an event "cart" records after the switch carries a message id no message published before it carried
    And the audit of the installation and the audit of each project record who switched, when, and from and to which database host

  Scenario: the shared database host is switched back as it was switched
    Given the shared database host was switched to a restore
    When the platform administrator switches the shared database host back
    Then "cart" and "lobby" hold every event they had recorded before the switch

  Scenario Outline: nobody but a platform administrator restores or switches the shared database host
    Given <who> is in
    When <who> asks to <act> the shared database host
    Then <who> is refused

    Examples:
      | who                               | act     |
      | an owner of the organization "shop" | restore |
      | an owner of the organization "shop" | switch  |
      | a member of the organization "shop" | restore |

  Scenario: a project with a database host of its own is untouched by a restore of the shared database host
    Given a completed restore of the shared database host
    And "ledger" has recorded an event since the restore point
    When the platform administrator switches the shared database host to the restore
    Then no instance of "ledger" is replaced
    And "ledger" still holds the event
