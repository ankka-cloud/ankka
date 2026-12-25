package ankka.javasdk.leaves;

/**
 * One thing read under a leave: {@code GET /projects/shop}, and how often it was answered or
 * refused.
 */
public record LeaveReading(String reading, long answered, long refused) {}
