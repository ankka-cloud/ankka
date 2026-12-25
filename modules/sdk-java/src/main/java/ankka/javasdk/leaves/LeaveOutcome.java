package ankka.javasdk.leaves;

import java.time.Instant;

/** What became of a request for a leave. */
public sealed interface LeaveOutcome {

  /** Nobody has answered yet. */
  record Open() implements LeaveOutcome {}

  /**
   * The person gave it: {@code leave} is what every other call names, and {@code bound} is when it
   * ends by itself.
   */
  record Given(String leave, LeavePerson person, Instant bound) implements LeaveOutcome {}

  record Declined() implements LeaveOutcome {}

  /** Nobody answered in time. */
  record Lapsed() implements LeaveOutcome {}
}
