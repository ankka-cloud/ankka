package ankka.agent.javasdk;

import ankka.agent.javasdk.bridge.AgentBridge;

/**
 * A model an agent is answered by, built by {@link ModelProviders}, or scripted by the test kit's
 * {@code TestModelProvider}.
 */
public interface ModelProvider {

  /** The name the service knows the provider by, in its variables and its traces. */
  String name();

  /**
   * This provider, under the same name, asking its model with {@code settings}. The provider it is
   * called on is unchanged, so one connection can answer some agents briefly and others at length.
   */
  default ModelProvider withSettings(ModelSettings settings) {
    return AgentBridge.withSettings(this, settings);
  }
}
