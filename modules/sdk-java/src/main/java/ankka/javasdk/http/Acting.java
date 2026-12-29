package ankka.javasdk.http;

import ankka.javasdk.leaves.ServiceRef;
import java.util.List;

/**
 * A service acting for a person under a leave the person gave it (feature 073): which service, by
 * its project and name, the leave, the service's own word for what the leave is for, and what the
 * leave allows: to read, or to change at {@code services} (feature 074). Read from {@link Principal#acting}, beside the person.
 */
public record Acting(
    String project,
    String service,
    String leave,
    String reference,
    String allows,
    List<ServiceRef> services) {

  /** What a read-only leave allows. */
  public static final String READ = "read";

  /** What a leave that allows changes at the services it names allows. */
  public static final String CHANGE = "change";

  public Acting {
    services = List.copyOf(services);
  }

  /** Under a leave that names no service. */
  public Acting(String project, String service, String leave, String reference, String allows) {
    this(project, service, leave, reference, allows, List.of());
  }

  /** Under a read-only leave. */
  public Acting(String project, String service, String leave, String reference) {
    this(project, service, leave, reference, READ);
  }

  /** Whether the leave lets the service read for the person and change nothing. */
  public boolean readOnly() {
    return allows.equals(READ);
  }

  /** Whether the leave lets the service change things for the person, at {@code services}. */
  public boolean allowsChanges() {
    return allows.equals(CHANGE);
  }
}
