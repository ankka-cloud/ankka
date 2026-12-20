Feature: A Rust service hosted as a process
  A service written in Rust is hosted as a process: one executable the platform runs its own
  program beside. A Rust developer adds the SDK to a project from the package registry, at the
  version of the platform they deploy to, and builds a process from it with nothing else installed
  by hand.

  Scenario: the Rust SDK added from the package registry builds a process
    Given a project with nothing installed
    When the developer adds the SDK for "Rust" from the package registry, asking for nothing more
    Then the project builds a service
    And the SDK carries its own copy of the protocol
    And every package the SDK needs was added with it

  Scenario: a Rust process's image holds its one executable and no language runtime
    Given a service "shop" written in "Rust"
    When the developer builds the image of "shop"
    Then the image holds the one executable of "shop"
    And the image holds no language runtime, no shell and no package manager
    And "shop" runs from the image beside the platform's own program

  Scenario: a Rust process whose handler fails says what the failure said
    Given a service "shop" written in "Rust" whose handler of the command "add-item" fails saying "out of stock"
    When a caller sends the command "add-item" to the cart "c1"
    Then the caller is told the command failed
    And the service says "out of stock" where the developer reads what it is doing
    And the next command to the cart "c1" is answered
