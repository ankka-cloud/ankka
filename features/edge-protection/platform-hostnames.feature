Feature: The platform's own hostnames answer the public only what the public needs
  The sign-in host has public paths, the ones a person signing in or a service checking a token
  needs, and every other path on it is closed: it answers the installation's trusted ranges and
  the installation's own addresses, and refuses anyone else before the issuer sees the request.
  What is public is a list of paths, so a path nobody thought of is closed. Sign-in attempts and
  token requests are limited for each client address by the platform, the same on every
  installation. The telemetry store answers the trusted ranges alone.

  Background:
    Given an installation whose trusted ranges are "203.0.113.0/24" and whose own addresses are "192.0.2.10"

  Scenario: the sign-in host answers anyone on its public paths
    When the client address "198.51.100.7" asks the sign-in host for the installation's issuer's keys
    Then the request is answered by the installation's issuer

  Scenario Outline: the sign-in host's closed paths refuse an address that is not trusted
    When the client address "198.51.100.7" asks the sign-in host for <what>
    Then the request is refused as not admitted
    And the request does not reach the installation's issuer

    Examples:
      | what                                   |
      | the issuer's administration            |
      | another issuer                         |
      | a path the issuer does not serve       |
      | the path "/"                           |

  Scenario: the sign-in host's closed paths answer a trusted address
    When the client address "203.0.113.9" asks the sign-in host for the issuer's administration
    Then the request is answered by the installation's issuer

  Scenario: the sign-in host's closed paths answer the installation's own addresses
    When the client address "192.0.2.10" asks the sign-in host for the issuer's administration
    Then the request is answered by the installation's issuer

  Scenario Outline: no way of writing a path makes a closed path of the sign-in host public
    When the client address "198.51.100.7" asks the sign-in host for <closed>, written <how>
    Then the request is not answered by the installation's issuer as a public path

    Examples:
      | closed                      | how                                                       |
      | the issuer's administration | with a parameter after its first element                  |
      | another issuer              | with a parameter after its name                           |
      | another issuer              | as a public path, a parameter and a climbing element      |
      | another issuer              | as a public path and a climbing element with a parameter  |
      | another issuer              | as a public path and a climbing element                   |
      | another issuer              | as a public path and an encoded climbing element          |
      | another issuer              | as a public path and a climbing element with encoded slashes |
      | another issuer              | with a doubled slash before its name                      |
      | the issuer's administration | with a doubled slash before it                            |
      | another issuer              | whose name begins with the name of the installation's     |
      | the issuer's administration | as what the issuer's pages load and a climbing element    |

  Scenario: an address is allowed "120" sign-in attempts a minute and refused beyond them
    When the client address "198.51.100.7" makes "200" sign-in attempts within "12" seconds
    Then "120" of the sign-in attempts reach the installation's issuer
    And "80" of the sign-in attempts are refused as over the limit

  Scenario: the installation's own addresses are held to the sign-in limit as anyone is
    When the client address "192.0.2.10" makes "200" sign-in attempts within "12" seconds
    Then "120" of the sign-in attempts reach the installation's issuer

  Scenario: the token route is limited for each address beside its limit for each client id
    When the client address "198.51.100.7" asks the token route for "200" machine tokens within "12" seconds, each with a different client id
    Then "120" of the requests reach the control plane
    And "80" of the requests are refused as over the limit

  Scenario: the telemetry store refuses an address that is not trusted
    Given the installation has a telemetry store
    When the client address "198.51.100.7" sends a request to the hostname of the telemetry store
    Then the request is refused as not admitted

  Scenario: the telemetry store answers a trusted address
    Given the installation has a telemetry store
    When the client address "203.0.113.9" sends a request to the hostname of the telemetry store
    Then the request is answered by the telemetry store

  Scenario: an installation that names no trusted ranges closes its closed paths to everyone but itself
    Given an installation that states no trusted ranges
    When the client address "198.51.100.7" asks the sign-in host for the issuer's administration
    Then the request is refused as not admitted

  Scenario: a member outside the trusted ranges signs in through the console
    Given a member whose client address is "198.51.100.7"
    When the member signs in through the console
    Then the member is signed in

  Scenario: a member outside the trusted ranges signs in from the command line
    Given a member whose client address is "198.51.100.7"
    When the member signs in from the command line
    Then the member is signed in

  Scenario: a local platform trusts the developer's machine
    Given a local platform
    When the developer asks the sign-in host for the issuer's administration from their machine
    Then the request is answered by the installation's issuer

  Scenario: a cluster without an issuer has no sign-in host and nothing left over for one
    Given a remote cluster
    Then the gateway of the remote cluster holds nothing for a sign-in host
