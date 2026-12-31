Feature: Reading what a message's publisher said of it
  A publisher gives each message an id, a type and a time beside its content. A consumer or a view
  that reads the topic is handed them with the message. A message that is delivered again has the id
  it had before, so a consumer that keeps the ids it has handled can tell a repeat from a new
  message. Whatever else a publisher sends beside a message is not handed over, so that nothing it
  sends is taken for the platform's word.

  Background:
    Given a consumer and a view that read the topic "payments"

  Scenario: a consumer and a view read the id, the type and the time of a message
    When a message is published to "payments" with the id "id-1", the type "paid" and the time "2026-12-31T10:00:00Z"
    Then the consumer and the view are each handed the id "id-1", the type "paid" and the time "2026-12-31T10:00:00Z"

  Scenario: a message that is delivered again has the id it had before
    Given a message with the id "id-2" that the consumer failed to handle
    When the message is delivered again
    Then the consumer is handed the id "id-2" again

  Scenario: what a publisher sends beside a message's attributes is not handed to a handler
    When a message is published to "payments" with the id "id-3" and a value named "x-internal"
    Then the consumer is handed the id "id-3"
    And the consumer is not handed "x-internal"
