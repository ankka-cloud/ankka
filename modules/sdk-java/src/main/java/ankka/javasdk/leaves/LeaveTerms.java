package ankka.javasdk.leaves;

import ankka.javasdk.http.Acting;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * What a leave is asked for. {@code reference} is the service's own word for what it is for, which
 * the person is shown and every record of an act under the leave names. {@code organizations} are
 * the ones it reaches, or every one the person is a member of when empty; {@code lasts} is how long
 * from when it is given, or as long as the installation allows when empty; {@code allows} is {@code
 * "read"}, or {@code "change"} at the {@code services} it names.
 */
public record LeaveTerms(
    String reference,
    Optional<List<String>> organizations,
    Optional<Duration> lasts,
    String allows,
    List<ServiceRef> services) {

  public LeaveTerms {
    Objects.requireNonNull(reference, "reference");
    organizations = organizations.map(List::copyOf);
    Objects.requireNonNull(lasts, "lasts");
    Objects.requireNonNull(allows, "allows");
    services = List.copyOf(services);
  }

  /** Naming no service, as a leave that only reads does. */
  public LeaveTerms(
      String reference,
      Optional<List<String>> organizations,
      Optional<Duration> lasts,
      String allows) {
    this(reference, organizations, lasts, allows, List.of());
  }

  /** To read, in every organization of the person's, for as long as the installation allows. */
  public static LeaveTerms of(String reference) {
    return new LeaveTerms(reference, Optional.empty(), Optional.empty(), Acting.READ);
  }

  /**
   * To change what the person may change at these services, one to ten of any project, and nowhere
   * else: each decides, as it does for the person, and only at a route its author marked {@code
   * @ChangesForPerson}. It reads there too, and reads nothing elsewhere.
   */
  public static LeaveTerms changing(List<ServiceRef> services, String reference) {
    return new LeaveTerms(
        reference, Optional.empty(), Optional.empty(), Acting.CHANGE, services);
  }

  /** Reaching these organizations and no other. */
  public LeaveTerms withOrganizations(String... organizations) {
    return new LeaveTerms(reference, Optional.of(List.of(organizations)), lasts, allows, services);
  }

  /** Lasting this long from when it is given. */
  public LeaveTerms withLasts(Duration lasts) {
    return new LeaveTerms(reference, organizations, Optional.of(lasts), allows, services);
  }
}
