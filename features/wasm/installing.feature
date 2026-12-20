Feature: Installing the Rust SDK
  A Rust developer adds the SDK to a project from the package registry, at the version of the
  platform they deploy to, and builds a process from it with nothing else installed by hand, or a module when the project asks
  for one. A project that builds a module is given nothing only a process needs.

  Scenario: the Rust SDK added from the package registry builds a process
    Given a project with nothing installed
    When the developer adds the SDK for "Rust" from the package registry, asking for nothing more
    Then the project builds a service
    And the SDK carries its own copy of the protocol
    And every package the SDK needs was added with it

  Scenario: the Rust SDK builds a module when a module is asked for
    Given a project with nothing installed
    When the developer adds the SDK for "Rust" from the package registry, asking for a module
    Then the project builds a module
    And no package that only a process needs was added to the project

  Scenario: a module built with the SDK asks the platform for nothing a process needs
    Given a project that built a module with the SDK for "Rust" before the SDK built a process
    When the developer builds the project as a module with the SDK as it is now
    Then the module asks the platform for what it asked for before and nothing more

  Scenario: a Rust process's image holds its one executable and no language runtime
    Given a service "shop" written in "Rust"
    When the developer builds the image of "shop"
    Then the image holds the one executable of "shop"
    And the image holds no language runtime, no shell and no package manager
    And "shop" runs from the image beside the platform's own program
