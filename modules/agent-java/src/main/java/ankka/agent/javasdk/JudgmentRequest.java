package ankka.agent.javasdk;

import java.time.Duration;
import java.util.List;

/**
 * One judgment a {@link JudgmentProvider} is asked for.
 *
 * @param state what the questions are about: a text, or a value as JSON when {@code structured}
 * @param structured whether {@code state} is a value's JSON rather than a text
 * @param questions the questions to answer, each a {@link ChoiceQuestion}, a {@link ScoreQuestion}
 *     or a {@link YesNoQuestion}
 * @param timeout how long the judgment may take, retries included
 */
public record JudgmentRequest(
    String state, boolean structured, List<Question<?>> questions, Duration timeout) {

  public JudgmentRequest {
    questions = List.copyOf(questions);
  }
}
