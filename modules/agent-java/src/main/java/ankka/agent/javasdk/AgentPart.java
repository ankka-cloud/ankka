package ankka.agent.javasdk;

import java.util.List;

/** One part of a streamed turn: text as it arrives, then, if the turn waits, its requests, last. */
public sealed interface AgentPart {

  record Text(String text) implements AgentPart {}

  /** The approval requests the turn waits on. Nothing follows it. */
  record AwaitingApproval(List<ApprovalRequest> requests) implements AgentPart {
    public AwaitingApproval {
      requests = List.copyOf(requests);
    }
  }
}
