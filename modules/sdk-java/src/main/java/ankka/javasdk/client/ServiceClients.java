package ankka.javasdk.client;

import ankka.javasdk.bridge.JavaLeaves;
import ankka.javasdk.leaves.Leaves;

/** Calls to other services, by name. Offered to endpoints; never to an entity. */
public interface ServiceClients {

  /** A service of this project. */
  ServiceClient of(String service);

  /** A service of another project, which must have granted this one. */
  ServiceClient of(String project, String service);

  /**
   * Acting for a person with their leave (feature 073). What a component offers as {@code
   * leaves()}: a call under a leave is a call to another service, and may be made wherever one may.
   */
  default Leaves leaves() {
    return JavaLeaves.unavailable();
  }
}
