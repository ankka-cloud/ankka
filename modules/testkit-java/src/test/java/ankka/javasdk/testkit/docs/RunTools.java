package ankka.javasdk.testkit.docs;

import ankka.agent.javasdk.Agents;
import ankka.agent.javasdk.Blueprint;
import ankka.agent.javasdk.BlueprintRegistry;
import ankka.agent.javasdk.FunctionTool;
import ankka.agent.javasdk.ModelProvider;
import ankka.agent.javasdk.RunContext;
import ankka.agent.javasdk.RunRef;
import ankka.agent.javasdk.Shape;
import ankka.agent.javasdk.Step;
import ankka.agent.javasdk.Worker;
import ankka.javasdk.Ankka;
import ankka.javasdk.ServiceBuilder;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

/** A tool that reads which run called it, and a blueprint whose ask and work steps call it. */
public final class RunTools {

  private RunTools() {}

  // docs:start run-context
  /** Which run the tool was told it serves, each time it was called: empty outside any run. */
  public static final List<Optional<RunRef>> SEEN = new CopyOnWriteArrayList<>();

  public static final FunctionTool TELL =
      FunctionTool.of(
          "tell",
          "Tells the test which run called it.",
          () -> {
            SEEN.add(RunContext.current());
            return "told";
          });
  // docs:end run-context

  private static final Shape TEXT = Shape.obj(Map.of("text", Shape.string()));

  private static final Blueprint TOLD =
      Blueprint.named("told")
          .input(TEXT)
          .worker(Worker.named("teller").instructions("You tell.").tools("tell").budget(8))
          .step(Step.named("asked").ask("teller").reads("input").result(TEXT))
          .step(Step.named("worked").work("teller").reads("asked").result(TEXT))
          .runBudget(20);

  public static ServiceBuilder service(ModelProvider model) {
    return Ankka.service("told")
        .withModule(
            Agents.module()
                .withModelProvider(model)
                .withBlueprints(c -> BlueprintRegistry.empty().tools(TELL).carrying(TOLD)));
  }
}
