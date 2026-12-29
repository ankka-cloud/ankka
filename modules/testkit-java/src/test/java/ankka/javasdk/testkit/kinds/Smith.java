package ankka.javasdk.testkit.kinds;

import ankka.javasdk.annotations.Body;
import ankka.javasdk.annotations.Command;
import ankka.javasdk.annotations.ComponentId;
import ankka.javasdk.annotations.Get;
import ankka.javasdk.annotations.Post;
import ankka.javasdk.annotations.Query;
import ankka.javasdk.annotations.Step;
import ankka.javasdk.component.Workflow;
import ankka.javasdk.effect.Effect;
import ankka.javasdk.effect.ReadOnlyEffect;
import ankka.javasdk.effect.StepEffect;
import ankka.javasdk.http.Acl;
import ankka.javasdk.http.HttpEndpoint;
import ankka.javasdk.http.Problem;
import ankka.javasdk.http.ProblemException;
import ankka.javasdk.leaves.LeaveOutcome;
import ankka.javasdk.leaves.LeaveRefused;
import ankka.javasdk.leaves.LeaveTerms;
import ankka.javasdk.leaves.LeavesUnavailable;
import ankka.javasdk.leaves.ServiceRef;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** A service that acts for people: it asks for a leave and calls the orders service under it. */
public class Smith extends HttpEndpoint {

  @Override
  protected Acl acl() {
    return Acl.allowAll();
  }

  private static String answered(Supplier<String> work) {
    try {
      return work.get();
    } catch (LeaveRefused refused) {
      throw new ProblemException(refused.problem());
    } catch (LeavesUnavailable out) {
      throw new ProblemException(
          new Problem(503, "Service Unavailable", String.valueOf(out.getMessage())));
    }
  }

  @Post("/smith/ask")
  public String ask(@Body String reference) {
    return answered(
        () ->
            leaves()
                .ask(
                    LeaveTerms.of(reference)
                        .withOrganizations("acme")
                        .withLasts(Duration.ofHours(2)))
                .code());
  }

  @Post("/smith/ask-changing")
  public String askChanging(@Body String reference) {
    var at = List.of(ServiceRef.of("shop", "core"));
    return answered(() -> leaves().ask(LeaveTerms.changing(at, reference)).code());
  }

  @Get("/smith/changes/{leave}")
  public String changes(String leave) {
    return answered(() -> leaves().changes(leave).services().toString());
  }

  @Get("/smith/outcome/{code}")
  public String outcome(String code) {
    return answered(
        () ->
            switch (leaves().outcome(code)) {
              case LeaveOutcome.Open o -> "open";
              case LeaveOutcome.Declined d -> "declined";
              case LeaveOutcome.Lapsed l -> "lapsed";
              case LeaveOutcome.Given g ->
                  g.leave()
                      + " "
                      + g.person().subject()
                      + (g.services().isEmpty() ? "" : " " + g.allows() + " " + g.services());
            });
  }

  /** The orders service, sent an Authorization the leave's token replaces. */
  @Get("/smith/orders/{leave}")
  public String orders(String leave) {
    return answered(
        () ->
            leaves()
                .acting(leave)
                .service("orders")
                .getText("/orders", Map.of("Authorization", "Bearer mine", "X-Kept", "yes")));
  }

  @Get("/smith/plane/{leave}")
  public String plane(String leave) {
    return answered(
        () -> String.valueOf(leaves().acting(leave).controlPlane().get("/projects").status()));
  }

  @Get("/smith/reads/{leave}")
  public String reads(String leave) {
    return answered(() -> leaves().reads(leave).readings().toString());
  }

  @Post("/smith/end/{leave}")
  public String end(String leave) {
    return answered(
        () -> {
          leaves().end(leave);
          return "ended";
        });
  }

  /** Asks in a step, which may, or in a command handler, which is refused. */
  @ComponentId("asking")
  public static class Asking extends Workflow<Asking.State> {

    public record State(String code) {}

    @Override
    protected State emptyState() {
      return new State("");
    }

    @Command("ask")
    public Effect<String> ask() {
      return effects().updateState(emptyState()).transitionTo(Asking::asking).thenReply("asked");
    }

    @Command("ask-now")
    public Effect<String> askNow() {
      return effects().reply(leaves().ask(LeaveTerms.of("now")).code());
    }

    @Step("asking")
    public StepEffect asking() {
      return stepEffects()
          .updateState(new State(leaves().ask(LeaveTerms.of("in-a-step")).code()))
          .thenEnd();
    }

    @Query("get")
    public ReadOnlyEffect<State> get() {
      return effects().reply(currentState());
    }
  }

  @Post("/smith/workflow/{id}")
  public String start(String id) {
    return componentClient().forWorkflow(id).call(Asking::ask).invoke();
  }

  @Post("/smith/workflow/{id}/now")
  public String startNow(String id) {
    return componentClient().forWorkflow(id).call(Asking::askNow).invoke();
  }
}
