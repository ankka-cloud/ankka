Feature: A database credential reaches one managed database, and the operator touches no cloud
  On a managed database a service logs in with a database credential, because a managed database
  does not know a service by a certificate of the installation's authority. Each service has one of
  its own, which logs in to that service's database and to no other on any database host. The cloud
  provider makes it and writes it once; neither the cloud provider nor the operator can read it
  back. A member may have it issued again: the service is restarted onto the new one, and the old
  one is refused once the rotation grace has passed. The service checks the certificate of its
  database before it sends anything, and a database host has no address outside the installation's
  network.

  Background:
    Given an installation whose database backend is managed

  Scenario Outline: a database credential is refused by another service's managed database
    Given a deployed service "cart" in the project "shop" with a managed database
    And a deployed service "ledger" in the project "<project>" with a managed database on the same database host
    When "cart" connects to the database of "ledger" with its own database credential
    Then the database of "ledger" refuses "cart"

    Examples:
      | project |
      | shop    |
      | bank    |

  Scenario: a service checks the certificate of its managed database before it sends its database credential
    Given a deployed service "cart" with a managed database
    When "cart" connects to its database
    Then "cart" checked the certificate of the database against the authority the fulfilment named before it sent its database credential

  Scenario: a service does not connect to a managed database whose certificate does not verify
    Given a deployed service "cart" whose managed database shows a certificate the authority "cart" trusts did not issue
    When "cart" starts
    Then "cart" does not connect to the database
    And "cart" reports that the certificate of the database did not verify

  Scenario Outline: neither the operator nor the cloud provider can read a database credential back
    Given a deployed service "cart" with a managed database
    When <who> tries to read the database credential of "cart"
    Then <who> is refused

    Examples:
      | who                |
      | the operator       |
      | the cloud provider |

  Scenario: a database credential issued again is a new one, and the old one is refused once the rotation grace has passed
    Given a deployed service "cart" with a managed database
    When a member asks for the database credential of "cart" to be issued again
    Then "cart" is restarted once the fulfilment says the new database credential is in place
    And "cart" connects to its database with a database credential that is not the one it had before, once it is restarted
    And the database credential "cart" had before logs in until the rotation grace has passed since the fulfilment, and the database of "cart" refuses it afterwards

  Scenario: the operator holds no client, credential or permission of the cloud and reads only the fulfilment
    Given a descriptor for a service "cart" that says nothing of a database
    And the operator of the installation
    When a member applies the descriptor
    Then the operator asks the cloud provider for the database of "cart" and reads what the cloud provider reports
    And the operator holds no client, credential or permission of the cloud's, and has no identity in the cloud account
    And a database is provisioned for "cart" on a database host

  Scenario: a database host has no address outside the installation's network
    Given a deployed service "cart" with a managed database
    When a workload outside the installation's network connects to the database host of "cart"
    Then the connection is refused before anything is exchanged

  Scenario: the timers of two services on one database host fire whatever the other does
    Given a deployed service "cart" in the project "shop" with a managed database
    And a deployed service "ledger" in the project "bank" with a managed database on the same database host
    And "cart" and "ledger" have each set a timer
    When the timers of both services are due
    Then the timer of "cart" fires
    And the timer of "ledger" fires
