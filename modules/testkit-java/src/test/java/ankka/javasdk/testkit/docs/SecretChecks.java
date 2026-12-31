package ankka.javasdk.testkit.docs;

import static org.junit.Assert.assertEquals;

import ankka.javasdk.testkit.WorkflowTestKit;

/** The secrets page's unit test, through the Java kit. */
public final class SecretChecks {

  private SecretChecks() {}

  /** What the workflow holds once its step has read the credential the test kept. */
  static ChargeWorkflow.ChargeState charged() {
    // docs:start unit-test
    var kit = WorkflowTestKit.of(ChargeWorkflow.class);
    kit.secrets().put("provider/acme", "sk-live-1234");
    var result = kit.call(ChargeWorkflow::start, new ChargeWorkflow.Charge("acme", 10));
    // The step read the credential, and recorded only that it charged.
    assertEquals(new ChargeWorkflow.ChargeState("acme", 12, "charged"), result.state());
    // docs:end unit-test
    return result.state();
  }
}
