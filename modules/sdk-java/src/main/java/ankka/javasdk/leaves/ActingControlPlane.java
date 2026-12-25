package ankka.javasdk.leaves;

import ankka.javasdk.client.ServiceResponse;

/** The control plane, read for a person: any {@code GET} route of it they may read. */
public interface ActingControlPlane {

  /**
   * {@code path} with its query, {@code /projects/shop}. Answers whatever the control plane does, a
   * refusal included, whose status and body say why.
   */
  ServiceResponse get(String path);
}
