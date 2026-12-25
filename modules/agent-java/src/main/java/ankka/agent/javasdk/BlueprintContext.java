package ankka.agent.javasdk;

import ankka.javasdk.client.ComponentClient;
import ankka.javasdk.client.ServiceClients;
import ankka.javasdk.leaves.Leaves;
import ankka.javasdk.secret.SecretStore;
import ankka.javasdk.storage.ObjectStorage;

/** What a blueprint registry is built from when the service starts: what its tools may call. */
public interface BlueprintContext {

  ComponentClient componentClient();

  ServiceClients services();

  /** Acting for a person with their leave (feature 073), wherever {@link #services} may be called. */
  default Leaves leaves() {
    return services().leaves();
  }

  SecretStore secrets();

  ObjectStorage storage();
}
