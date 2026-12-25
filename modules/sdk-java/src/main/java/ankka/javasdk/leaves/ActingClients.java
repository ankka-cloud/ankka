package ankka.javasdk.leaves;

import ankka.javasdk.client.ServiceClient;

/** Clients whose requests carry a token under one leave. */
public interface ActingClients {

  /** A service in this service's own project. */
  ServiceClient service(String name);

  /** A service in another project. It needs no grant: it admits the person. */
  ServiceClient service(String project, String name);

  /** The control plane, as the person may read it. */
  ActingControlPlane controlPlane();
}
