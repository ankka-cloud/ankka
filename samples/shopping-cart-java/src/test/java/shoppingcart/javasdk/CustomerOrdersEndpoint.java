package shoppingcart.javasdk;

import ankka.javasdk.annotations.AnswersForCaller;
import ankka.javasdk.annotations.Body;
import ankka.javasdk.annotations.ChangesForPerson;
import ankka.javasdk.annotations.Get;
import ankka.javasdk.annotations.OnlyReads;
import ankka.javasdk.annotations.Post;
import ankka.javasdk.annotations.RefusesActingServices;
import ankka.javasdk.http.Acl;
import ankka.javasdk.http.HttpEndpoint;
import java.util.List;
import java.util.function.Supplier;

/** A signed-in customer's orders, read by them or by a service acting for them. */
public class CustomerOrdersEndpoint extends HttpEndpoint {

  /** The issuers the service's environment lists; a test holds a rule of its own here. */
  static Supplier<Acl> rule = Acl::oidc;

  @Override
  protected Acl acl() {
    return rule.get();
  }

  // docs:start acting-service
  /** The principal is the person either way; {@code acting} is the service that asked for them. */
  @Get("/customer/orders")
  public String orders() {
    var person = principal().orElseThrow();
    return person
        .acting()
        .map(
            service ->
                "the orders of "
                    + person.subject()
                    + ", read by "
                    + service.project()
                    + "/"
                    + service.service()
                    + " for "
                    + service.reference())
        .orElse("the orders of " + person.subject());
  }
  // docs:end acting-service

  // docs:start acting-marks
  /** A search that is a POST: it changes nothing, so a read-only leave opens it. */
  @Post("/customer/orders/search")
  @OnlyReads
  @AnswersForCaller
  public List<String> search(@Body String text) {
    return List.of(principal().orElseThrow().subject() + "'s order of " + text);
  }

  /** Answered to the person's own token, and to no service acting for them. */
  @Get("/customer/addresses")
  @RefusesActingServices
  public List<String> addresses() {
    return List.of("1 Analytical Row");
  }
  // docs:end acting-marks

  // docs:start acting-change-route
  /**
   * Places an order as the person. A leave that allows changes opens it where it names this
   * service, because the route says so. A read-only leave does not open it.
   */
  @Post("/customer/orders")
  @ChangesForPerson
  public String place() {
    return "placed for " + principal().orElseThrow().subject();
  }
  // docs:end acting-change-route

  /** No mark, and not a GET: no leave opens it. The person changes their address themselves. */
  @Post("/customer/addresses")
  public String move() {
    return "moved";
  }
}
