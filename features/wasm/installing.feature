Feature: Installing the Rust SDK
  A Rust developer adds the SDK to a project from the package registry, at the version of the
  platform they deploy to, and builds a module or a process from it with nothing else installed by
  hand. A project that builds a module is given nothing only a process needs.

  Scenario: the Rust SDK added from the package registry builds a module
    Given a project with nothing installed
    When the developer adds the SDK for "Rust" from the package registry, asking for nothing more
    Then the project builds a module
    And every package the SDK needs was added with it

  Scenario: a module built with the SDK asks the platform for nothing a process needs
    Given a project that built a module with the SDK for "Rust" before the SDK built a process
    When the developer builds the project with the SDK as it is now
    Then the module asks the platform for what it asked for before and nothing more
    And no package that only a process needs was added to the project

  Scenario: the Rust SDK builds a process when a process is asked for
    Given a project with nothing installed
    When the developer adds the SDK for "Rust" from the package registry, asking for a process
    Then the project builds a service
    And the SDK carries its own copy of the protocol
    And every package the SDK needs was added with it

  Scenario: a Rust process's image holds its one executable and no language runtime
    Given a service "shop" written in "Rust"
    When the developer builds the image of "shop"
    Then the image holds the one executable of "shop"
    And the image holds no language runtime, no shell and no package manager
    And "shop" runs from the image beside the platform's own program
