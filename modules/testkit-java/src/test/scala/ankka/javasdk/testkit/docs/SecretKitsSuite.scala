package ankka.javasdk.testkit.docs

import ankka.javasdk.client.CommandException
import ankka.javasdk.testkit.kinds.{SecretUsers, TreeNode}
import ankka.javasdk.testkit.{AgentTestKit, ConsumerTestKit, TestModelProvider, WorkflowTestKit}
import ankka.testkit.LogCapturing

import scala.jdk.OptionConverters.*

/**
 * The Java consumer, workflow and agent kits each hold the secret store of the component it drives.
 */
class SecretKitsSuite extends munit.FunSuite with LogCapturing:

  private val placed = TreeNode.Placed("a", "")

  test("a workflow's step reads the secret a test kept, and without one it fails") {
    assertEquals(SecretChecks.charged(), ChargeWorkflow.ChargeState("acme", 12, "charged"))
    val kit     = WorkflowTestKit.of(classOf[ChargeWorkflow])
    val without = kit.call(DocsRefs.startCharge, ChargeWorkflow.Charge("acme", 10))
    assertNotEquals(without.state().status, "charged")
  }

  test("a test reads what a consumer kept, and each kit's store is its own") {
    val kit = ConsumerTestKit.of(classOf[SecretUsers.Keeper])
    kit.onMessage(placed): Unit
    assertEquals(kit.secrets().get("node/a").toScala, Some("kept"))
    assertEquals(
      ConsumerTestKit.of(classOf[SecretUsers.Keeper]).secrets().get("node/a").toScala,
      None
    )
  }

  test("an agent reads the secret a test kept") {
    val model = TestModelProvider().expectText("done")
    val kit   = AgentTestKit.of(classOf[SecretUsers.Asker], model)
    kit.secrets().put("provider/acme", "sk-1")
    assertEquals(kit.call(SecretUsers.ask, "provider/acme").reply(), "done")
    assert(model.lastRequest().contains("holding sk-1"), model.lastRequest())
  }

  test("a name a running service would refuse is refused") {
    val kit = ConsumerTestKit.of(classOf[SecretUsers.Keeper])
    intercept[CommandException](kit.secrets().put("no spaces", "v")): Unit
    intercept[CommandException](kit.secrets().put("empty", "")): Unit
  }
