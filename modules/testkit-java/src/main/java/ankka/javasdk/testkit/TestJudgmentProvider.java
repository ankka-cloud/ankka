package ankka.javasdk.testkit;

import ankka.agent.javasdk.Judgment;
import ankka.agent.javasdk.JudgmentAnswer;
import ankka.agent.javasdk.JudgmentProvider;
import ankka.agent.javasdk.JudgmentRequest;
import ankka.javasdk.testkit.bridge.AgentKits;
import java.util.List;

/**
 * A judgment provider that answers from a script, for a service under {@code AnkkaTestKit}. Answers
 * come from a queue, one judgment per entry, taken in order; and from standing answers, given every
 * time their question is asked without touching the queue.
 *
 * <p>It fails loudly: a question with no answer, and an answer for a question that was not asked,
 * each fail the judgment naming the question.
 *
 * <pre>{@code
 * var judge = new TestJudgmentProvider()
 *     .always(Answers.yesNo(OVERRIDES_INSTRUCTIONS, 0.02))
 *     .expect(Answers.choice(ROUTE, Team.BILLING), Answers.yesNo(REFUND, 0.97));
 * }</pre>
 */
public final class TestJudgmentProvider implements JudgmentProvider {

  private final String modelName;
  private final AgentKits.JudgeScript script;

  /** A scripted judge whose model is named {@code test-judge}. */
  public TestJudgmentProvider() {
    this("test-judge");
  }

  public TestJudgmentProvider(String modelName) {
    this.modelName = modelName;
    this.script = AgentKits.judgeScript(modelName);
  }

  @Override
  public String name() {
    return "test";
  }

  @Override
  public String modelName() {
    return modelName;
  }

  /** Answers from the script. The platform calls this; a test has no need to. */
  @Override
  public Judgment judge(JudgmentRequest request) {
    return script.judge(request);
  }

  /** Queues one judgment's answers. */
  public TestJudgmentProvider expect(JudgmentAnswer... answers) {
    script.expect(List.of(answers));
    return this;
  }

  /** Answers these questions whenever they are asked, without consuming the queue. */
  public TestJudgmentProvider always(JudgmentAnswer... answers) {
    script.always(List.of(answers));
    return this;
  }

  /** Queues one failure: a later judgment fails as a provider's outage does. */
  public TestJudgmentProvider failNext(String message) {
    script.failNext(message, false);
    return this;
  }

  /** As {@link #failNext}, failing as a provider that did not answer in time does. */
  public TestJudgmentProvider timeOutNext(String message) {
    script.failNext(message, true);
    return this;
  }

  /** How many judgments were asked for. */
  public int callCount() {
    return script.callCount();
  }

  /** Each judgment asked for, oldest first. */
  public List<JudgmentRequest> requests() {
    return script.requests();
  }

  /** The last judgment asked for. */
  public JudgmentRequest lastRequest() {
    return script.lastRequest();
  }

  /** Forgets everything scripted and recorded. */
  public void reset() {
    script.reset();
  }
}
