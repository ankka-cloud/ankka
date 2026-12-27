package ankka.javasdk.routes;

import ankka.javasdk.Done;
import ankka.javasdk.annotations.*;
import ankka.javasdk.http.Acl;
import ankka.javasdk.http.HttpEndpoint;
import ankka.javasdk.spi.RouteRegistrar;
import java.util.List;

/** The marks of feature 073, on handlers and on routes declared in code. */
public class MarkedRoutes extends HttpEndpoint implements RouteRegistrar {

  @Override
  protected Acl acl() {
    return Acl.allowAll();
  }

  @Post("/marked/search")
  @OnlyReads
  @AnswersForCaller
  public Done search() {
    return Done.done();
  }

  @Post("/marked/change")
  @ChangesForPerson
  public Done change() {
    return Done.done();
  }

  @Post("/marked/save")
  public Done save() {
    return Done.done();
  }

  @Override
  public List<Declaration> routes() {
    var mine =
        new Description(
            List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), true);
    return List.of(
        new Declaration(
            "POST", "/marked/coded", null, (r, p, b) -> null, List.of(mine), true, true),
        new Declaration("POST", "/marked/plain", null, (r, p, b) -> null));
  }

  /** The marks on a class reach every route, declared by annotation or in code. */
  @OnlyReads
  @AnswersForCaller
  public static class Whole extends MarkedRoutes {

    @Post("/whole/save")
    public Done whole() {
      return Done.done();
    }
  }

  /** The two marks a request is held to are inherited, as an ACL is. */
  public static class Child extends Whole {

    @Post("/child/save")
    public Done child() {
      return Done.done();
    }
  }
}
