package ankka.javasdk.leaves;

import ankka.javasdk.http.Acting;
import java.time.Instant;
import java.util.List;

/** What became of a request for a leave. */
public sealed interface LeaveOutcome {

  /** Nobody has answered yet. */
  record Open() implements LeaveOutcome {}

  /**
   * The person gave it: {@code leave} is what every other call names, and {@code bound} is when it
   * ends by itself. It {@code allows} {@code "read"} or {@code "change"}, the second at {@code
   * services}.
   */
  record Given(
      String leave, LeavePerson person, Instant bound, String allows, List<ServiceRef> services)
      implements LeaveOutcome {

    public Given {
      services = List.copyOf(services);
    }

    /** One that only reads. */
    public Given(String leave, LeavePerson person, Instant bound) {
      this(leave, person, bound, Acting.READ, List.of());
    }
  }

  record Declined() implements LeaveOutcome {}

  /** Nobody answered in time. */
  record Lapsed() implements LeaveOutcome {}
}
