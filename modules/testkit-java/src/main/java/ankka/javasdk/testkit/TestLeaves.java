package ankka.javasdk.testkit;

import ankka.javasdk.http.Acting;
import ankka.javasdk.leaves.ServiceRef;
import ankka.javasdk.testkit.bridge.ServiceKit;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * The people a service under test asks for a leave (feature 073): {@code kit.leaves()}. The service
 * asks as it would of the control plane, the test answers for the person, and the tokens the service
 * then takes are real and signed, so a route in the same test admits them by the same check as in a
 * cluster.
 *
 * <pre>{@code
 * var asked = kit.leaves().next();
 * var leave = kit.leaves().give(asked.code(), "ada");
 * kit.leaves().end(leave);
 * }</pre>
 *
 * There is no control plane behind it: {@code leaves().reads} is empty and {@code
 * acting(leave).controlPlane()} is refused.
 */
public final class TestLeaves {

  private final ServiceKit kit;

  TestLeaves(ServiceKit kit) {
    this.kit = kit;
  }

  /**
   * A leave a service asked for, and the code that answers it: to {@code "read"}, or to {@code
   * "change"} at {@code services}.
   */
  public record Asked(
      String code,
      String project,
      String service,
      String reference,
      Optional<List<String>> organizations,
      Instant openUntil,
      String allows,
      List<ServiceRef> services) {

    /** One that only reads. */
    public Asked(
        String code,
        String project,
        String service,
        String reference,
        Optional<List<String>> organizations,
        Instant openUntil) {
      this(code, project, service, reference, organizations, openUntil, Acting.READ, List.of());
    }
  }

  /**
   * The URL of the issuer a person signs in with here: what a service that admits one of {@link
   * #personToken}'s, or a token under a leave given with no issuer named, lists.
   */
  public String issuer() {
    return kit.leaves().issuer();
  }

  /** The oldest leave asked for that {@code next} has not answered with yet, waiting for one. */
  public Asked next() {
    return next(Duration.ofSeconds(30));
  }

  public Asked next(Duration within) {
    return kit.nextLeave(within);
  }

  /** Gives the leave asked for under {@code code}, as {@code person}; answers the leave's id. */
  public String give(String code, String person) {
    return give(code, person, issuer());
  }

  /**
   * {@link #give(String, String)} as a person who signed in with {@code issuer}, by its URL, which
   * a service that answers a token under the leave must list.
   */
  public String give(String code, String person, String issuer) {
    return kit.leaves().give(code, person, issuer);
  }

  public void decline(String code) {
    kit.leaves().decline(code);
  }

  /** Ends the leave, as the person who gave it. */
  public void end(String leave) {
    kit.leaves().end(leave);
  }

  /** The leaves given that still stand. */
  public List<String> standing() {
    return kit.standingLeaves();
  }

  /** A person's own token from {@link #issuer}, whose audience is {@code local}. */
  public String personToken(String person) {
    return kit.leaves().personToken(person);
  }

  /** Stops answering, as a control plane that is out does. The kit stops it too. */
  public void stop() {
    kit.leaves().stop();
  }
}
