Feature: A managed project database asks for replicas and survives losing its primary
  A project with a database host of its own asks for replicas, and the cloud runs them and promotes
  one when the primary is lost. How a replica is kept is the cloud's: the fulfilment says what was
  made, and the status says it, including when it is not what was asked. The shared database host
  runs the replicas the installation asks for, and a project on it asks for none of its own.

  Background:
    Given an installation whose database backend is managed

  Scenario: an owner asks for replicas and the database host of the project runs them
    Given a project "bank" on a database host of its own
    When an owner asks for "1" replica for "bank"
    Then the database host request for "bank" asks for "1" replica
    And the status of the project "bank" says how many of the primary and its replicas are ready, as the fulfilment reports

  Scenario: a lost primary of a database host is replaced by a promoted replica and the services go on writing without a redeploy
    Given a project "bank" on a database host of its own with "1" replica
    And a deployed service "wallet" in the project "bank" that is writing
    When the primary of the database host of "bank" is lost
    Then a replica is promoted
    And "wallet" goes on writing with no instance replaced by a member
    And "wallet" holds every write the database acknowledged

  Scenario: the status says the replicas the cloud provider made when they are not the replicas the project asked for
    Given a project "bank" on a database host of its own
    When an owner asks for "3" replicas for "bank" and the fulfilment says "1" was made
    Then the status of the project "bank" says that "3" were asked for and "1" was made, as the cloud provider said it

  Scenario: a project on the shared database host cannot ask for replicas of its own
    Given a project "shop" on the shared database host
    When an owner asks for "1" replica for "shop"
    Then the owner is refused
    And the refusal says that the shared database host runs the replicas the installation asks for

  Scenario: the shared database host runs the replicas the installation asks for
    Given the installation asks for "1" replica for the shared database host
    When the shared database host is made
    Then the database host request with the purpose "shared" asks for "1" replica

  Scenario: a member who is not an owner is refused replicas for a database host
    Given a project "bank" on a database host of its own
    And a member of the organization "bank" who is not an owner is in
    When the member asks for "1" replica for "bank"
    Then the member is refused
