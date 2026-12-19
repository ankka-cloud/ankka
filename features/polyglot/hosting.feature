Feature: Choosing how a service is hosted
  A service written outside the platform's own languages is hosted as a process, and one whose
  language can be built to a module can be hosted as a module instead. The developer chooses for
  each service. The same code is built either way, except where it declares what only a process
  can do, and a caller cannot tell which hosting answered.

  Scenario: one service's code built as a process and as a module answers a caller the same
    Given the reference service written in "Rust", built as a process
    And the same code built as a module
    When the conformance suite runs against each
    Then every behaviour a module is asked for passes against both
    And every behaviour only a process is asked for passes against the process

  Scenario: a Rust process whose handler fails says what the failure said
    Given a service "shop" written in "Rust" whose handler of the command "add-item" fails saying "out of stock"
    When a caller sends the command "add-item" to the cart "c1"
    Then the caller is told the command failed
    And the service says "out of stock" where the developer reads what it is doing
    And the next command to the cart "c1" is answered

  Scenario Outline: code that declares what only a process can do does not build as a module
    Given a service "notices" written in "Rust" that declares <declared>
    When the developer builds "notices" as a module
    Then "notices" does not build
    And "notices" builds as a process

    Examples:
      | declared                                    |
      | a socket route                              |
      | a route that streams its reply              |
      | an agent whose reply is read as a stream    |
      | a tool that requires approval               |
      | a watch on a view                           |

  Scenario: a handler that waits is written once and runs in a process and in a module
    Given a service "orders" written in "Rust" whose workflow step calls the service "stock" and waits for its answer
    When "orders" is built as a process and as a module
    Then the step runs in each and is answered by "stock"
    And the step's code is the same in both

  Scenario Outline: an image built for one hosting and described as the other is named in the report of its service
    Given an image "shop" built as <built>
    When a member applies a descriptor for the service "shop" with the image "shop" as <described>
    Then "shop" is not ready
    And the report of "shop" says that its image looks built as <built>

    Examples:
      | built     | described |
      | a process | a module  |
      | a module  | a process |
