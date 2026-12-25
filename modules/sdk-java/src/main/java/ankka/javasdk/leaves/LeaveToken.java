package ankka.javasdk.leaves;

import java.time.Instant;

/** A token under a leave, and when its life ends. */
public record LeaveToken(String value, Instant expiresAt) {}
