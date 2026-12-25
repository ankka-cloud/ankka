Feature: The lifecycle of a deployed service
  The lifecycle of a deployed service says what its instances are doing now. It follows what happens
  in the cluster with no member doing anything, and a service that cannot be run says why.

  Scenario: a service whose only instance stops is unavailable until the instance is replaced
    Given a deployed service "cart" that is ready with 1 instance
    When the instance of "cart" stops
    Then the lifecycle of "cart" is "Unavailable"
    And the lifecycle of "cart" is "Ready" once the instance is replaced

  Scenario: an image that does not exist is reported as failed, with the reason
    Given no image "cart:missing" exists
    When a member applies a descriptor for the service "cart" with the image "cart:missing"
    Then the lifecycle of "cart" is "Failed"
    And the report names the image "cart:missing" and why it could not be run

  Scenario: the status of a service says since when it has been in its lifecycle state
    Given a deployed service "cart" that is ready with 1 instance
    And the instance of "cart" has stopped
    When a member reads the status of "cart"
    Then the status of "cart" says that it has been "Unavailable" since the control plane recorded that the instance stopped

  Scenario: a report that restates the same lifecycle state does not change when the status began
    Given a deployed service "cart" whose status says it has been "Ready" since a time
    When the cluster reports "cart" as "Ready" again
    Then the status of "cart" says it has been "Ready" since the same time

  Scenario: the status of a service last reported before statuses were timed says no time until its lifecycle state next changes
    Given a deployed service "cart" whose lifecycle "Ready" was recorded before statuses were timed
    When a member reads the status of "cart"
    Then the status of "cart" says no time
    And once the lifecycle of "cart" next changes, the status says since when
