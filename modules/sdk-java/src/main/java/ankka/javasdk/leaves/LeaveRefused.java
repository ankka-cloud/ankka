package ankka.javasdk.leaves;

import ankka.javasdk.http.Problem;

/** The control plane refused, for {@link #reason}, in its words. */
public final class LeaveRefused extends RuntimeException {

  private static final long serialVersionUID = 1L;

  private final Problem problem;

  public LeaveRefused(Problem problem) {
    super(problem.detail());
    this.problem = problem;
  }

  /** Why, in the control plane's words. */
  public String reason() {
    return problem.detail();
  }

  /** The refusal with the status its code maps to, to answer a caller with. */
  public Problem problem() {
    return problem;
  }
}
