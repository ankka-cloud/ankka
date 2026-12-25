package shoppingcart.javasdk;

import ankka.javasdk.annotations.AnswersForCaller;
import ankka.javasdk.annotations.OnlyReads;
import ankka.javasdk.annotations.Post;
import ankka.javasdk.http.Acl;
import ankka.javasdk.http.HttpEndpoint;

/** One route marked by annotations, for features/openapi-documents/marks.feature. */
public class MarkedPlayersEndpoint extends HttpEndpoint {
  @Override
  protected Acl acl() {
    return Acl.allowAll();
  }

  @Post("/players/me/search")
  @OnlyReads
  @AnswersForCaller
  public String search() {
    return "found";
  }
}
