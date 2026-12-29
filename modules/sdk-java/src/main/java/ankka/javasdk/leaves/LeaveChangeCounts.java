package ankka.javasdk.leaves;

import java.util.List;

/** Every service a leave that allows changes names, one that has told of nothing included. */
public record LeaveChangeCounts(List<ServiceChanges> services) {

  public LeaveChangeCounts {
    services = List.copyOf(services);
  }
}
