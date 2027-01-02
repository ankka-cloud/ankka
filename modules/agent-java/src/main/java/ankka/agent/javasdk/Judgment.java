package ankka.agent.javasdk;

import ankka.agent.javasdk.bridge.AgentBridge;
import java.util.List;

/**
 * The answers a judgment gave, read through the questions that were asked: {@code
 * judgment.answer(ROUTE).choice()}. A handler that replies with one declares {@code
 * AgentEffect<Judgment>}; it is stored and sent as the Scala SDK's judgment is.
 */
public interface Judgment {

  /**
   * The answer to {@code question}, typed. Throws when the judgment holds no answer to it, or an
   * answer of another kind: a question that was not asked has no answer.
   */
  <A> A answer(Question<A> question);

  boolean contains(Question<?> question);

  /** The model that answered. */
  String model();

  /** The judgment a {@link JudgmentProvider} gives: the model that answered, and its answers. */
  static Judgment of(String model, List<JudgmentAnswer> answers) {
    return of(model, answers, 0, 0);
  }

  /** As {@link #of(String, List)}, with the tokens the judgment spent. */
  static Judgment of(
      String model, List<JudgmentAnswer> answers, int inputTokens, int outputTokens) {
    return AgentBridge.judgmentOf(model, answers, inputTokens, outputTokens);
  }
}
