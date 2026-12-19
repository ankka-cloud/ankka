Feature: A project database is on the shared database host or on a database host of the project's own
  A managed installation has one shared database host, which holds the project database of every
  project that asked for none of its own. An owner may ask for a database host of the project's own, and for
  its class, before its first database is provisioned; from then on where its project database is
  does not change. A database host is made in the installation's location, encrypted with its
  wrapping key when it names one, and the status of a project says which database host it is on.

  Background:
    Given an installation whose database backend is managed

  Scenario: a project that asks for nothing has its project database on the shared database host
    Given a project "shop" with no services, for which no database host of its own was asked
    When a member applies a descriptor for the service "cart" in the project "shop" that says nothing of a database
    Then the database of "cart" is provisioned on the shared database host

  Scenario: a project that asks for a database host of its own is given one, and no other project is on it
    Given a project "bank" with no services
    And an owner has asked for a database host of its own for "bank" with the class "large"
    When a member applies a descriptor for the service "ledger" in the project "bank" that says nothing of a database
    Then the operator writes a database host request for "bank" with the purpose "project" and the class "large"
    And the database of "ledger" is provisioned on the database host of "bank"
    And no database of any other project is on the database host of "bank"

  Scenario: the shared database host is asked for once, however many projects are on it
    Given no project has a provisioned database
    When members apply descriptors for services in the projects "shop" and "games" at the same moment
    Then the operator writes one database host request with the purpose "shared"
    And the databases of both services are provisioned on the shared database host

  Scenario Outline: a project with a provisioned database cannot change its database host
    Given a deployed service "cart" in the project "shop" with a managed database on <where>
    When an owner asks for <change> for "shop"
    Then the owner is refused
    And the refusal says that a project database cannot be moved

    Examples:
      | where                      | change                          |
      | the shared database host   | a database host of its own      |
      | a database host of its own | the shared database host        |
      | a database host of its own | another class for its database host |

  Scenario: an installation that allows no database host of a project's own refuses one
    Given the installation allows no database host of a project's own
    And a project "bank" with no services
    When an owner asks for a database host of its own for "bank"
    Then the owner is refused
    And the refusal says that the installation allows only the shared database host

  Scenario: a member who is not an owner is refused a database host of a project's own
    Given a project "bank" with no services
    And a member of the organization "bank" who is not an owner is in
    When the member asks for a database host of its own for "bank"
    Then the member is refused

  Scenario: a project that names a location of its own is given a database host of its own in that location
    Given a project "bank" with no services that names the location "frankfurt"
    And an owner has asked for a database host of its own for "bank"
    When a member applies a descriptor for the service "ledger" in the project "bank" that says nothing of a database
    Then the operator writes a database host request for "bank" with the purpose "project" and the location "frankfurt"

  Scenario: a project that names a location of its own is refused a database on the shared database host
    Given a project "bank" with no services that names the location "frankfurt"
    And the shared database host is in the location "london"
    When a member applies a descriptor for the service "ledger" in the project "bank" that says nothing of a database
    Then no database is provisioned for "ledger"
    And the status of the project "bank" says that a project in a location of its own needs a database host of its own

  Scenario: a class the cloud provider does not know fails the database host request in the provider's words
    Given a project "bank" with no services
    And an owner has asked for a database host of its own for "bank" with the class "colossal"
    When a member applies a descriptor for the service "ledger" in the project "bank" that says nothing of a database
    Then the fulfilment of the database host request for "bank" is "Failed"
    And the status of the project "bank" says why, as the cloud provider said it
    And no instance of "ledger" starts

  Scenario: a database host is encrypted with the installation's wrapping key when it names one
    Given the installation names a wrapping key
    When the shared database host is made
    Then the database host request names the wrapping key
    And the fulfilment says the database host is encrypted with it

  Scenario Outline: the status of a project says which database host its project database is on
    Given a deployed service in the project "<project>" with a managed database on <where>
    When a member reads the status of the project "<project>"
    Then the status says that the project database of "<project>" is managed and is on <where>

    Examples:
      | project | where                      |
      | shop    | the shared database host   |
      | bank    | a database host of its own |
