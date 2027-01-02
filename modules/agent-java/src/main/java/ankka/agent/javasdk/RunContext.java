package ankka.agent.javasdk;

import ankka.agent.javasdk.bridge.AgentBridge;
import java.util.Optional;

/** Which run of a blueprint a tool is serving, so what it writes can say which run wrote it. */
public final class RunContext {

  private RunContext() {}

  /**
   * The run the calling tool or handler serves, empty outside one. Read it on the thread the tool
   * was called on: work the tool hands to another thread sees none.
   */
  public static Optional<RunRef> current() {
    return AgentBridge.currentRun();
  }
}
