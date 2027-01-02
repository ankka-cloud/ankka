package ankka.javasdk.testkit.docs;

import ankka.agent.javasdk.AgentClients;
import ankka.agent.javasdk.Answers;
import ankka.javasdk.client.ComponentClient;
import ankka.javasdk.testkit.AnkkaTestKit;
import ankka.javasdk.testkit.TestJudgmentProvider;
import ankka.javasdk.testkit.TestModelProvider;

/** The judgments page's tests, as a Java test writes them. */
public final class JudgeScripts {

  private JudgeScripts() {}

  // docs:start test-service
  public static final TestModelProvider model = new TestModelProvider();
  public static final TestJudgmentProvider judge = new TestJudgmentProvider();

  public static AnkkaTestKit start() {
    return AnkkaTestKit.start(TriageCalls.service(model, judge));
  }
  // docs:end test-service

  public static void guarded(ComponentClient client) {
    // docs:start testing
    // Standing answers for the guardrail, asked on every request.
    judge.always(
        Answers.yesNo(TriageAgent.Safety.OVERRIDES_INSTRUCTIONS, 0.02),
        Answers.yesNo(TriageAgent.Safety.GIVES_MEDICAL_ADVICE, 0.01),
        Answers.score(TriageAgent.Safety.HOSTILITY, 0),
        Answers.choice(TriageAgent.Safety.TOPIC, "general"));
    // One scripted reply per turn, for the text model.
    model.expectText("Your order ships tomorrow.").expectText("It left the warehouse today.");

    var agent = AgentClients.forAgent(client, "s-both");
    var first = agent.call(TriageAgent::guarded).invoke("Where is my order?");
    var second = agent.call(TriageAgent::guarded).invoke("And now?");

    assertEquals("Your order ships tomorrow.", first);
    assertEquals("It left the warehouse today.", second);
    assertEquals(4, judge.callCount()); // an input and an output check per call
    assertEquals(2, model.callCount());
    // docs:end testing
  }

  private static void assertEquals(Object expected, Object actual) {
    if (!expected.equals(actual)) throw new AssertionError(actual + " is not " + expected);
  }
}
