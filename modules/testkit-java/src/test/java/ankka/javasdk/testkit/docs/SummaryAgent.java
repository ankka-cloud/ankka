package ankka.javasdk.testkit.docs;

import ankka.agent.javasdk.Agent;
import ankka.agent.javasdk.AgentEffect;
import ankka.agent.javasdk.Memory;
import ankka.agent.javasdk.MemoryFilter;
import ankka.javasdk.annotations.Command;
import ankka.javasdk.annotations.ComponentId;

// docs:start summary
/** Combines what the specialists said, reading it back from the session they all wrote to. */
@ComponentId("summary-agent")
public class SummaryAgent extends Agent {

  @Command("summarise")
  public AgentEffect<String> summarise(String destination) {
    return effects()
        .systemMessage(
            "You write short trip briefs. Combine what the specialists said into two sentences.")
        .userMessage("Write a brief for a trip to " + destination + ".")
        // Each by its role, which is its component id unless its settings name another.
        .memory(
            Memory.session()
                .filtered(
                    MemoryFilter.all()
                        .includeFromAgentId("weather-agent")
                        .includeFromAgentId("activity-agent")
                        .includeFromAgentId("budget")))
        .thenReply();
  }
}
// docs:end summary
