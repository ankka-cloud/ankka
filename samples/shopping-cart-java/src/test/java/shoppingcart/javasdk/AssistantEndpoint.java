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
import java.time.Duration;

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
}
// docs:end acting-leaves
