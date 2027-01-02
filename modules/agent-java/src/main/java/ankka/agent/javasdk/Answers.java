package ankka.agent.javasdk;

import ankka.agent.javasdk.bridge.AgentBridge;
import java.util.List;
import java.util.Map;

/**
 * Answers to a judgment's questions: what a {@link JudgmentProvider} gives, and what a test scripts.
 * Each is checked against its question as it is built, so an answer the question could never receive
 * is refused where it is written, with an {@code IllegalArgumentException} naming the question.
 *
 * <p>An answer is given by its value alone, with probabilities and a confidence consistent with it,
 * or by its full probabilities, from which the value and the confidence follow.
 */
public final class Answers {

  private Answers() {}

  /** The option chosen, with all the probability on it. */
  public static <T> JudgmentAnswer choice(ChoiceQuestion<T> question, T choice) {
    return choice(question, choice, 1.0);
  }

  /** The option chosen, with this confidence, from 0 to 1. */
  public static <T> JudgmentAnswer choice(
      ChoiceQuestion<T> question, T choice, double confidence) {
    return AgentBridge.answerChoice(question, choice, confidence);
  }

  /** Every option's probability, which sum to 1; the choice is the most probable. */
  public static <T> JudgmentAnswer choiceWith(
      ChoiceQuestion<T> question, Map<T, Double> probabilities) {
    return AgentBridge.answerChoiceWith(question, probabilities);
  }

  /** Where on the scale, from 0 to the top level; split between the two levels either side. */
  public static JudgmentAnswer score(ScoreQuestion question, double score) {
    return AgentBridge.answerScore(question, score);
  }

  /** Every level's probability, in order, which sum to 1; the score is their weighted mean. */
  public static JudgmentAnswer scoreWith(ScoreQuestion question, List<Double> probabilities) {
    return AgentBridge.answerScoreWith(question, probabilities);
  }

  /** The probability that the answer is yes. */
  public static JudgmentAnswer yesNo(YesNoQuestion question, double probability) {
    return AgentBridge.answerYesNo(question, probability);
  }
}
