package ankka.javasdk.component;

import ankka.javasdk.client.WorkflowLifecycle;
import java.util.Map;
import java.util.Optional;

/** The change a view or consumer is handling. */
public interface ChangeContext {

  /** The source id: the entity's or workflow's id, or the message's subject. */
  String subject();

  /** The change's position in its source. */
  long sequenceNumber();

  /** Whether the change was made in this installation rather than replicated into it. */
  boolean localOrigin();

  /** The installation the change was made in, when the source is replicated. */
  Optional<String> installation();

  /**
   * Where the workflow stood once the effect that recorded this state was applied, for a change
   * read from a workflow; empty for any other source.
   */
  Optional<WorkflowLifecycle> standing();

  /**
   * Of a message read from a topic, its CloudEvents attributes by lower-case name: {@code ce-id},
   * {@code ce-type} and {@code ce-time} among them, each only when the publisher sent it. Empty for
   * a change from an entity or a workflow. A message handed over again carries the same ones, so
   * {@code ce-id} is what tells a repeat from a new message.
   */
  default Map<String, String> metadata() {
    return Map.of();
  }
}
