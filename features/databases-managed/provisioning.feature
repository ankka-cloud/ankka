Feature: A managed database provisioned for every deployed service
  On an installation whose database backend is managed, a deployed service whose descriptor says
  nothing of a database is given one of its own in the cloud account. The operator asks the cloud
  provider for it and reads the fulfilment; nothing in the descriptor or the service differs from an
  installation whose project databases are in the cluster. The database outlives the service's
  instances and the service itself, and a project database made in the cluster stays there.

  Background:
    Given an installation whose database backend is managed

  Scenario: a service whose descriptor says nothing of a database is given a managed database of its own
    Given a project "shop" with no services
    When a member applies a descriptor for the service "cart" in the project "shop" that says nothing of a database
    Then the operator writes a database request for "cart" and a database credential request for "cart"
    And a database is provisioned for "cart" on a database host
    And every instance of "cart" is ready, connected to the database of "cart"
    And the report of "cart" says that its database was provisioned and that it is managed

  Scenario: what a service recorded in a managed database outlives its instances
    Given a deployed service "cart" with a managed database
    And "cart" has recorded an event
    When "cart" is restarted
    Then "cart" still holds the event

  Scenario: each service of a project is given a managed database of its own
    Given a deployed service "cart" in the project "shop" with a managed database
    When a member applies a descriptor for the service "payments" in the project "shop" that says nothing of a database
    Then a database is provisioned for "payments" on the database host of "shop"
    And the database of "payments" is not the database of "cart"

  Scenario: applying a descriptor again asks for nothing new and keeps what the service recorded
    Given a deployed service "cart" with a managed database
    And "cart" has recorded an event
    When a member applies the same descriptor for "cart" again
    Then no cloud request is written that was not written before
    And "cart" still holds the event

  Scenario: a deleted service applied again finds the managed database it had
    Given a deployed service "cart" with a managed database
    And "cart" has recorded an event
    And "cart" has since been deleted
    When a member applies a descriptor for the service "cart" in the same project
    Then the fulfilment of the database request for "cart" is "Recovered"
    And the report of "cart" says that its database was recovered
    And "cart" still holds the event

  Scenario: a service that waits for a database host says what it waits for
    Given a project "shop" whose database host is not yet made
    When a member applies a descriptor for the service "cart" in the project "shop" that says nothing of a database
    Then within 1 minute the report of "cart" says that it waits for its database host, with the detail of the fulfilment
    And no instance of "cart" starts until the database of "cart" is provisioned

  Scenario: a project database made in the cluster stays in the cluster when the installation turns to managed
    Given a deployed service "cart" in the project "shop" whose project database was made in the cluster
    When a member applies a descriptor for the service "payments" in the project "shop" that says nothing of a database
    Then a database is provisioned for "payments" in the project database of "shop" in the cluster
    And no cloud request is written for a database of "shop"

  Scenario: a service that declares a database of its own is asked nothing for on a managed installation
    Given a descriptor for the service "cart" that declares a database of its own
    When a member applies the descriptor
    Then no cloud request is written for a database of "cart"
    And the report of "cart" says that its database was supplied
