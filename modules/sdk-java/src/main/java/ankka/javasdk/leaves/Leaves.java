package ankka.javasdk.leaves;

/**
 * Acting for a person, with their leave (feature 073): {@code leaves()} wherever a component may
 * call another service. The service asks for a leave and shows the person the code it is given;
 * once they give it, the service reads as them, never more than they may read, until the leave ends.
 *
 * <pre>{@code
 * var asked = leaves().ask(LeaveTerms.of("meeting-42").withOrganizations("acme"));
 * // show the person asked.code(), and asked.address() when there is one
 * if (leaves().outcome(asked.code()) instanceof LeaveOutcome.Given given) {
 *   leaves().acting(given.leave()).service("shop", "orders").get("/orders", Orders.class);
 * }
 * }</pre>
 *
 * The service's descriptor must declare {@code actsForPeople}. Every call blocks, as a call to
 * another service does. What the control plane refuses is a {@link LeaveRefused} in its words;
 * where none is reachable, or it does not answer, a {@link LeavesUnavailable}.
 */
public interface Leaves {

  /** Asks a person's leave, under a code that is open for ten minutes. */
  LeaveRequest ask(LeaveTerms terms);

  /** What became of a request this service made. */
  LeaveOutcome outcome(String code);

  /**
   * A token under a leave, to send as a bearer. It lives five minutes; one is kept and handed out
   * again until ten seconds before its life ends. {@link #acting} takes and sends it for you.
   */
  LeaveToken token(String leave);

  /** Ends a leave this service was given. Ending one that has ended says nothing. */
  void end(String leave);

  /** How often each thing was read on the control plane under a leave, answered and refused. */
  LeaveReadCounts reads(String leave);

  /** Clients whose requests are made for the person who gave the leave. */
  ActingClients acting(String leave);
}
