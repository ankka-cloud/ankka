package ankka.javasdk.routes;

import ankka.javasdk.annotations.Get;
import ankka.javasdk.annotations.NeedsToken;
import ankka.javasdk.http.Acl;
import ankka.javasdk.http.AuthDecision;
import ankka.javasdk.http.HttpEndpoint;

/** An endpoint whose ACL asks for a token in a function of its own, and says so. */
@NeedsToken
public class TokenRoutes extends HttpEndpoint {
  @Override
  protected Acl acl() {
    return Acl.authenticate(request -> AuthDecision.unauthenticated("Bearer"));
  }

  @Get("/own")
  public String own() {
    return "own";
  }
}
