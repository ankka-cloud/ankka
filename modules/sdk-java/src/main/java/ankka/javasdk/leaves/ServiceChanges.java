package ankka.javasdk.leaves;

/**
 * What {@code service} was asked to change under a leave: how often it did, and how often it or the
 * leave refused. A failure of the service is neither.
 */
public record ServiceChanges(ServiceRef service, long answered, long refused) {}
