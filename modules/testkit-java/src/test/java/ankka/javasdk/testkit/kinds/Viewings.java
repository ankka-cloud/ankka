package ankka.javasdk.testkit.kinds;

import ankka.javasdk.annotations.Command;
import ankka.javasdk.annotations.ComponentId;
import ankka.javasdk.annotations.Query;
import ankka.javasdk.component.ActingAttribution;
import ankka.javasdk.component.EventSourcedEntity;
import ankka.javasdk.effect.Effect;
import ankka.javasdk.effect.ReadOnlyEffect;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Who viewed an order, and the service that acted for them, as the event's context says. */
@ComponentId("viewings")
public class Viewings extends EventSourcedEntity<Viewings.State, Viewings.Viewed> {

  public record State(List<String> by) {}

  public record Viewed(int n) {}

  private static String named(Optional<String> person, Optional<ActingAttribution> acting) {
    return person.orElse("nobody")
        + acting
            .map(a -> " by " + a.project() + "/" + a.service() + " for " + a.reference())
            .orElse("");
  }

  @Override
  protected State emptyState() {
    return new State(List.of());
  }

  @Override
  protected State applyEvent(State state, Viewed event) {
    var by = new ArrayList<>(state.by());
    by.add(named(eventContext().attribution(), eventContext().acting()));
    return new State(by);
  }

  /** Answers who the command's own context names. */
  @Command("view")
  public Effect<String> view() {
    var viewer = named(context().attribution(), context().acting());
    return effects().persist(new Viewed(currentState().by().size())).thenReply(s -> viewer);
  }

  @Query("list")
  public ReadOnlyEffect<State> list() {
    return effects().reply(currentState());
  }
}
