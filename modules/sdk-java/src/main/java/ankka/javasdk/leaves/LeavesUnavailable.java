package ankka.javasdk.leaves;

import org.jspecify.annotations.Nullable;

/** No control plane is configured, or it did not answer. */
public final class LeavesUnavailable extends RuntimeException {

  private static final long serialVersionUID = 1L;

  public LeavesUnavailable(String reason, @Nullable Throwable cause) {
    super(reason, cause);
  }
}
