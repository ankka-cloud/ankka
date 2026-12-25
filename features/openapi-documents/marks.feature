Feature: A route says that it only reads, and that it answers for its caller
  A route's author marks a route as only reading, and as answering for its caller. Both marks are
  part of the route description and are written in the OpenAPI document, so a reader need not
  guess either from a route tag or a summary.

  Background:
    Given a service "players" with an HTTP endpoint for the path "/players"

  Scenario: a route marked as only reading says so in the document
    Given the route "POST /players/search" is marked as only reading
    When the developer writes the service's OpenAPI document
    Then the document says that the route "POST /players/search" only reads

  Scenario: a route marked as answering for its caller says so in the document
    Given the route "GET /players/me" is marked as answering for its caller
    When the developer writes the service's OpenAPI document
    Then the document says that the route "GET /players/me" answers for its caller

  Scenario: a route with neither mark says neither
    Given the route "GET /players/{playerId}" has neither mark and the route tag "reads"
    When the developer writes the service's OpenAPI document
    Then the document says neither that the route "GET /players/{playerId}" only reads nor that it answers for its caller

  Scenario: a mark stated for an endpoint applies to every route in it
    Given the endpoint is marked as answering for its caller
    And the endpoint has the routes "GET /players/me" and "GET /players/me/messages"
    When the developer writes the service's OpenAPI document
    Then the document says that each of those routes answers for its caller

  Scenario Outline: a route's marks are in the document in every language that has one
    Given the service "players" is written in "<language>"
    And the route "POST /players/me/search" is marked as only reading and as answering for its caller
    When the developer writes the service's OpenAPI document
    Then the document says that the route "POST /players/me/search" only reads and answers for its caller

    Examples:
      | language |
      | scala    |
      | java     |
      | kotlin   |
