package ankka.javasdk.testkit.kinds;

import ankka.javasdk.grpc.GrpcEndpoint;
import ankka.javasdk.http.Acl;
import io.grpc.health.v1.HealthCheckResponse;
import io.grpc.health.v1.HealthGrpc;

/** A service definition protoc generated, which reflection can describe; nobody may call it. */
public class HealthEndpoint extends GrpcEndpoint {

  public HealthEndpoint() {
    super(HealthGrpc.getServiceDescriptor());
    unary(HealthGrpc.getCheckMethod(), request -> HealthCheckResponse.getDefaultInstance());
    serverStream(HealthGrpc.getWatchMethod(), request -> subscriber -> {});
  }

  @Override
  protected Acl acl() {
    return Acl.denyAll();
  }
}
