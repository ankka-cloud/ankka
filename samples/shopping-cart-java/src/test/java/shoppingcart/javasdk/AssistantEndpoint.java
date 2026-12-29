package shoppingcart.javasdk;

import ankka.javasdk.Done;
import ankka.javasdk.annotations.Get;
import ankka.javasdk.annotations.Post;
import ankka.javasdk.http.Acl;
import ankka.javasdk.http.HttpEndpoint;
import ankka.javasdk.http.Problem;
import ankka.javasdk.http.ProblemException;
import ankka.javasdk.leaves.LeaveOutcome;
import ankka.javasdk.leaves.LeaveRefused;
import ankka.javasdk.leaves.LeaveTerms;
import ankka.javasdk.leaves.ServiceRef;
import java.time.Duration;
import java.util.List;
import java.util.stream.Collectors;

/** An assistant that reads a customer's orders for them, once they give it leave to. */
// docs:start acting-leaves
public class AssistantEndpoint extends HttpEndpoint {

  /** Only somebody signed in asks: what is read for a person is answered to that person. */
  @Override
  protected Acl acl() {
    return CustomerOrdersEndpoint.rule.get();
  }

  /** Asks for a leave for one conversation, and answers the code to show the person. */
  @Post("/assistant/{conversation}/leave")
  public String ask(String conversation) {
    var terms = LeaveTerms.of(conversation).withLasts(Duration.ofHours(1));
    return leaves().ask(terms).code();
  }

  /** What became of it. Once given, the outcome names the leave and the person it is from. */
  @Get("/assistant/leaves/{code}")
  public String outcome(String code) {
    return switch (leaves().outcome(code)) {
      case LeaveOutcome.Given given -> "given";
      case LeaveOutcome.Open open -> "not answered yet";
      case LeaveOutcome.Declined declined -> "declined";
      case LeaveOutcome.Lapsed lapsed -> "nobody answered in time";
    };
  }

  /** The leave given under a code, to the person who gave it and to nobody else. */
  private String givenByCaller(String code) {
    var caller = request().principal().orElseThrow().subject();
    if (leaves().outcome(code) instanceof LeaveOutcome.Given given
        && given.person().subject().equals(caller)) {
      return given.leave();
    }
    throw new ProblemException(Problem.forbidden("you gave no leave under this code"));
  }

  /** Reads the person's orders from another service, as the person. */
  @Get("/assistant/orders/{code}")
  public String orders(String code) {
    var leave = givenByCaller(code);
    try {
      return leaves().acting(leave).service("orders").getText("/customer/orders");
    } catch (LeaveRefused refused) {
      throw new ProblemException(refused.problem()); // the person ended it, say
    }
  }

  /** Ends the leave when the conversation is over. */
  @Post("/assistant/leaves/{code}/end")
  public Done end(String code) {
    leaves().end(givenByCaller(code));
    return Done.done();
  }
  // docs:end acting-leaves

  // docs:start acting-change-ask
  /** The one service the leave allows changes at, by its project and its name. */
  private static final ServiceRef ORDERS = new ServiceRef("shop", "orders");

  /** Asks to change what the person may change at the orders service, and nowhere else. */
  @Post("/assistant/{conversation}/leave/orders")
  public String askToOrder(String conversation) {
    return leaves().ask(LeaveTerms.changing(List.of(ORDERS), conversation)).code();
  }

  /** Places an order as the person. The orders service decides, and may refuse. */
  @Post("/assistant/orders/{code}/place")
  public String place(String code) {
    var leave = givenByCaller(code);
    try {
      var orders = leaves().acting(leave).service(ORDERS.project(), ORDERS.name());
      var answer = orders.request("POST", "/customer/orders", null, null);
      if (answer.status() != 200) {
        throw new ProblemException(new Problem(answer.status(), "Not ordered", answer.text()));
      }
      return answer.text();
    } catch (LeaveRefused refused) {
      throw new ProblemException(refused.problem());
    }
  }

  /** How often the orders service made a change under the leave, and how often it was refused. */
  @Get("/assistant/orders/{code}/changes")
  public String changes(String code) {
    return leaves().changes(givenByCaller(code)).services().stream()
        .map(at -> at.service().name() + ": " + at.answered() + " made, " + at.refused() + " refused")
        .collect(Collectors.joining(", "));
  }
  // docs:end acting-change-ask
}
