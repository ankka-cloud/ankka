Feature: A managed project database is backed up by the cloud, and a failure is seen
  A database host is backed up from its making, with an archive that reaches any moment of its
  retention window. Nobody asks for it and nobody can turn it off. The status of a project says of
  its database host what it says of a project database in the cluster: that it is backed up, when
  its last base backup completed, the earliest moment it can be restored to and how far behind its
  archive is. A failure is on the status and the metric before anyone needs the backup. A managed
  project database needs no backup target and has no backup bucket.

  Background:
    Given an installation whose database backend is managed

  Scenario: a managed project database is backed up from the moment its database host is made
    Given a project "bank" with no services and a database host of its own asked for
    When a member applies a descriptor for the service "ledger" in the project "bank" that says nothing of a database
    Then the database host request for "bank" asks for backups and an archive for the retention window of the installation
    And the fulfilment says that the database host of "bank" is backed up

  Scenario Outline: the status of a project on a managed project database says what the status of any backed up project says
    Given a project "<project>" that is backed up, on <where>
    When a member reads the status of the project "<project>"
    Then the status says that "<project>" is backed up, when its last base backup completed, the earliest moment it can be restored to and how far behind its archive is
    And the status says those of <where>

    Examples:
      | project | where                      |
      | shop    | the shared database host   |
      | bank    | a database host of its own |

  Scenario: a database host the cloud stops backing up is reported on the status and as a metric within 5 minutes
    Given a project "bank" that is backed up, on a database host of its own
    When the fulfilment of the database host request for "bank" says that its backups are failing
    Then within 5 minutes the status of the project "bank" says that its backups are failing, and why
    And the metric the platform exports for the backups of "bank" reports the failure

  Scenario: a managed project database needs no backup target and has no backup bucket
    Given an installation with no backup target
    And a deployed service "ledger" in the project "bank" with a managed database
    When a member reads the status of the project "bank"
    Then the status says that "bank" is backed up
    And no bucket request with the purpose "backup" is written for "bank"

  Scenario: a project that asks for a longer retention window has it on a database host of its own
    Given a project "bank" on a database host of its own
    When a member sets the retention window of "bank" to "90 days"
    Then the database host request for "bank" asks for a retention window of "90 days"
    And the status of the project "bank" says the earliest moment it can be restored to as the cloud provider reports it

  Scenario: a project on the shared database host cannot ask for a retention window of its own
    Given a project "shop" on the shared database host
    When a member sets the retention window of "shop" to "90 days"
    Then the member is refused
    And the refusal says that the shared database host keeps the retention window of the installation
