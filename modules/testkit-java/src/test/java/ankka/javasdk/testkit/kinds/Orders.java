package ankka.javasdk.testkit.kinds;

import ankka.javasdk.annotations.ChangesForPerson;
import ankka.javasdk.annotations.Get;
import ankka.javasdk.annotations.OnlyReads;
import ankka.javasdk.annotations.Post;
import ankka.javasdk.annotations.RefusesActingServices;
import ankka.javasdk.bridge.TestAcls;
import ankka.javasdk.http.Acl;
import ankka.javasdk.http.Acting;
import ankka.javasdk.http.HttpEndpoint;
import ankka.javasdk.spi.RouteRegistrar;
import java.util.List;
import java.util.TreeSet;

/** Routes for a signed-in person, and for a service acting for one (feature 073). */
public class Orders extends HttpEndpoint implements RouteRegistrar {

  @Override
  protected Acl acl() {
    return TestAcls.tokens();
  }

  @Get("/orders/whose")
  public String whose() {
    var person = principal().orElseThrow();
    return person.subject()
        + " "
        + new TreeSet<>(person.roles())
        + person.acting().map(Acting::reference).map(r -> " for " + r).orElse("");
  }

  @Post("/orders")
  public String place() {
    return "placed";
  }

  @Post("/orders/search")
  @OnlyReads
  public String search() {
    return "found";
  }

  @Post("/orders/{id}/change")
  @ChangesForPerson
  public String change(String id) {
    var acting = principal().orElseThrow().acting();
    return id + acting.map(a -> " " + a.allowsChanges() + " " + a.services()).orElse(" hers");
  }

  @Get("/orders/mine")
  @RefusesActingServices
  public String mine() {
    return "mine";
  }

  @Post("/orders/{id}/viewed")
  @OnlyReads
  public String viewed(String id) {
    return componentClient().forEventSourcedEntity(id).call(Viewings::view).invoke();
  }

  @Get("/orders/{id}/viewings")
  public List<String> viewings(String id) {
    return componentClient().forEventSourcedEntity(id).call(Viewings::list).invoke().by();
  }

  @Override
  public List<Declaration> routes() {
    return List.of(
        new Declaration(
            "POST", "/coded/search", null, (r, p, b) -> "found", List.of(), true, false),
        new Declaration("GET", "/coded/mine", null, (r, p, b) -> "mine", List.of(), false, true),
        new Declaration(
            "POST", "/coded/change", null, (r, p, b) -> "changed", List.of(), false, false, true),
        new Declaration("POST", "/coded/plain", null, (r, p, b) -> "placed"));
  }

  /** Two marks that contradict each other: the service does not start. */
  public static class Contradicted extends HttpEndpoint {
    @Override
    protected Acl acl() {
      return TestAcls.tokens();
    }

    @Post("/contradicted")
    @OnlyReads
    @ChangesForPerson
    public String both() {
      return "both";
    }
  }

  /** The mark on the class is every route's. */
  @ChangesForPerson
  public static class Desk extends HttpEndpoint {
    @Override
    protected Acl acl() {
      return TestAcls.tokens();
    }

    @Post("/desk")
    public String write() {
      return "written";
    }
  }

  /** Every route is answered to the person alone. */
  @RefusesActingServices
  public abstract static class ForThePersonAlone extends HttpEndpoint {
    @Override
    protected Acl acl() {
      return TestAcls.tokens();
    }
  }

  /** Its base class's mark is its own. */
  public static class Diary extends ForThePersonAlone {
    @Get("/diary")
    public String read() {
      return "dear diary";
    }
  }
}
