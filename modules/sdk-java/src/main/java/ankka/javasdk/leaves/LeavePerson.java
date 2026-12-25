package ankka.javasdk.leaves;

import java.util.Optional;

/** The person who gave a leave. */
public record LeavePerson(String subject, Optional<String> display) {}
