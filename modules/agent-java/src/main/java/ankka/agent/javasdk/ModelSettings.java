package ankka.agent.javasdk;

import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;

/**
 * What a model is asked with: the most it may write, whether it may reason first, how hard it
 * works, and a sampling temperature. What is not set is the provider's own, and a setting an
 * endpoint does not take is withheld rather than failing the call. Immutable; each method returns a
 * new one. Given to a provider with {@link ModelProvider#withSettings}.
 */
public final class ModelSettings {

  private final OptionalInt maxTokens;
  private final boolean thinking;
  private final Optional<Effort> effort;
  private final OptionalDouble temperature;

  private ModelSettings(
      OptionalInt maxTokens,
      boolean thinking,
      Optional<Effort> effort,
      OptionalDouble temperature) {
    this.maxTokens = maxTokens;
    this.thinking = thinking;
    this.effort = effort;
    this.temperature = temperature;
  }

  /** The provider's own: 16000 tokens, thinking on, no effort and no temperature given. */
  public static ModelSettings defaults() {
    return new ModelSettings(
        OptionalInt.empty(), true, Optional.empty(), OptionalDouble.empty());
  }

  /** The most tokens the model may produce in one turn; at least one. */
  public ModelSettings maxTokens(int tokens) {
    if (tokens < 1) {
      throw new IllegalArgumentException("maxTokens is at least 1, not " + tokens);
    }
    return new ModelSettings(OptionalInt.of(tokens), thinking, effort, temperature);
  }

  /** Whether the model may reason before it answers. */
  public ModelSettings thinking(boolean on) {
    return new ModelSettings(maxTokens, on, effort, temperature);
  }

  public ModelSettings effort(Effort effort) {
    return new ModelSettings(maxTokens, thinking, Optional.of(effort), temperature);
  }

  /** A sampling temperature, withheld from a model that refuses one, as Claude's do. */
  public ModelSettings temperature(double temperature) {
    if (!(temperature >= 0) || Double.isInfinite(temperature)) {
      throw new IllegalArgumentException(
          "temperature is a number from 0 upwards, not " + temperature);
    }
    return new ModelSettings(maxTokens, thinking, effort, OptionalDouble.of(temperature));
  }

  public OptionalInt maxTokens() {
    return maxTokens;
  }

  public boolean thinking() {
    return thinking;
  }

  public Optional<Effort> effort() {
    return effort;
  }

  public OptionalDouble temperature() {
    return temperature;
  }
}
