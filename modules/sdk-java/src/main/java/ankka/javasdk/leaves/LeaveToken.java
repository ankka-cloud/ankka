package ankka.javasdk.leaves;

import java.time.Instant;

/** A token under a leave, and when its life ends. */
public record LeaveToken(String value, Instant expiresAt) {

  /** Without the value, which opens what the leave opens for whoever reads a log. */
  @Override
  public String toString() {
    return "LeaveToken[value=***, expiresAt=" + expiresAt + "]";
  }
}
