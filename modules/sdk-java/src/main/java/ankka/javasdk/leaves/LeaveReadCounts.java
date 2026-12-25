package ankka.javasdk.leaves;

import java.util.List;

/** What was read on the control plane under one leave. */
public record LeaveReadCounts(List<LeaveReading> readings) {

  public LeaveReadCounts {
    readings = List.copyOf(readings);
  }
}
