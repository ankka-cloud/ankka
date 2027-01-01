package ankka.javasdk.testkit.docs;

import ankka.javasdk.annotations.Delete;
import ankka.javasdk.annotations.Get;
import ankka.javasdk.annotations.RouteAcl;
import ankka.javasdk.http.Acl;
import ankka.javasdk.http.AuthDecision;
import ankka.javasdk.http.HttpEndpoint;
import ankka.javasdk.http.Principal;

// docs:start route-acl
/**
 * One endpoint, two audiences: reading a cart is public, purging one is not. {@code @RouteAcl}
 * names the method whose ACL replaces the endpoint's for that route.
 */
public class MixedRoutes extends HttpEndpoint {

  @Override
  protected Acl acl() {
    return Acl.allowAll();
  }

  @Get("/mixed/{cartId}")
  public String read(String cartId) {
    return "cart:" + cartId;
  }

  @Delete("/mixed/{cartId}")
  @RouteAcl("support")
  public String purge(String cartId) {
    return "purged:" + cartId + " by " + principal().orElseThrow().subject();
  }

  private Acl support() {
    return Acl.authenticate(
        request ->
            request
                .header("X-Support-Id")
                .map(id -> AuthDecision.allow(Principal.of(id)))
                .orElseGet(() -> AuthDecision.unauthenticated("realm=\"support\"")));
  }
}
// docs:end route-acl
