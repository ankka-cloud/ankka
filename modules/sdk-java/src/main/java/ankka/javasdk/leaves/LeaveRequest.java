package ankka.javasdk.leaves;

import java.time.Instant;
import java.util.Optional;

/** A leave asked for: the code the person answers, and the page, where there is a console. */
public record LeaveRequest(String code, Optional<String> address, Instant openUntil) {}
