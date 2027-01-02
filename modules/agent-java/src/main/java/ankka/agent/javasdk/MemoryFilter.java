package ankka.agent.javasdk;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Which of a session's messages an agent reads: those of the agents it names, or everyone's when it
 * names none. Immutable; each method returns a new one.
 */
public final class MemoryFilter {

  private final Set<String> agentIds;
  private final boolean toolResults;

  private MemoryFilter(Set<String> agentIds, boolean toolResults) {
    this.agentIds = Set.copyOf(agentIds);
    this.toolResults = toolResults;
  }

  /** Every message of the session. */
  public static MemoryFilter all() {
    return new MemoryFilter(Set.of(), true);
  }

  /**
   * Adds an agent whose messages are read, by the role it records them under: its {@link
   * AgentSettings#role}, or its component id when it has none. A message of any agent added is read.
   */
  public MemoryFilter includeFromAgentId(String agentId) {
    Set<String> more = new LinkedHashSet<>(agentIds);
    more.add(agentId);
    return new MemoryFilter(more, toolResults);
  }

  /** Leaves out what tools answered, keeping the conversation. */
  public MemoryFilter withoutToolResults() {
    return new MemoryFilter(agentIds, false);
  }

  /** The agents whose messages are read; everyone's when empty. */
  public Set<String> agentIds() {
    return agentIds;
  }

  /** Whether what tools answered is read. */
  public boolean toolResults() {
    return toolResults;
  }
}
