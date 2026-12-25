package ankka.javasdk.http;

/**
 * A service acting for a person under a leave the person gave it (feature 073): which service, by
 * its project and name, the leave, the service's own word for what the leave is for, and what the
 * leave allows. Read from {@link Principal#acting}, beside the person.
 */
public record Acting(
    String project, String service, String leave, String reference, String allows) {

  /** What a read-only leave allows; the only kind of leave there is. */
  public static final String READ = "read";

  /** Under a read-only leave. */
  public Acting(String project, String service, String leave, String reference) {
    this(project, service, leave, reference, READ);
  }

  /** Whether the leave lets the service read for the person and change nothing. */
  public boolean readOnly() {
    return allows.equals(READ);
  }
}
