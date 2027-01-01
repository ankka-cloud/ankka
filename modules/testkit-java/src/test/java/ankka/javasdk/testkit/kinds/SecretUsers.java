package ankka.javasdk.testkit.kinds;

import ankka.agent.javasdk.Agent;
import ankka.agent.javasdk.AgentCommandRef;
import ankka.agent.javasdk.AgentEffect;
import ankka.javasdk.annotations.Command;
import ankka.javasdk.annotations.ComponentId;
import ankka.javasdk.component.ChangeSource;
import ankka.javasdk.component.Consumer;
import ankka.javasdk.effect.ConsumerEffect;

/** A consumer that keeps a secret and an agent that reads one. */
public final class SecretUsers {

  private SecretUsers() {}

  @ComponentId("secret-consumer")
  public static class Keeper extends Consumer<TreeNode.Placed, String> {
    @Override
    protected ChangeSource<TreeNode.Placed> source() {
      return ChangeSource.of(TreeNode.class);
    }

    @Override
    protected ConsumerEffect<String> onChange(TreeNode.Placed placed) {
      secrets().put("node/" + placed.name(), "kept");
      return effects().ignore();
    }
  }

  /** Puts the secret in what the model is asked, which only a test would do. */
  @ComponentId("secret-agent")
  public static class Asker extends Agent {
    @Command("ask")
    public AgentEffect<String> ask(String name) {
      return effects().userMessage("holding " + secrets().get(name).orElse("(none)")).thenReply();
    }
  }

  public static final AgentCommandRef<Asker, String, String> ask = Asker::ask;
}
