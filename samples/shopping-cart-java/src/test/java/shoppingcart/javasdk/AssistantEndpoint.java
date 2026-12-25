package shoppingcart.javasdk;

import ankka.javasdk.Done;
import ankka.javasdk.annotations.Get;
import ankka.javasdk.annotations.Post;
import ankka.javasdk.http.Acl;
import ankka.javasdk.http.HttpEndpoint;
import ankka.javasdk.http.ProblemException;
import ankka.javasdk.leaves.LeaveOutcome;
import ankka.javasdk.leaves.LeaveRefused;
import ankka.javasdk.leaves.LeaveTerms;
import java.time.Duration;

/** An assistant that reads a customer's orders for them, once they give it leave to. */
// docs:start acting-leaves
public class AssistantEndpoint extends HttpEndpoint {

  @Override
  protected Acl acl() {
    return Acl.allowAll();
  }

  /** Asks for a leave for one conversation, and answers the code to show the person. */
  @Post("/assistant/{conversation}/leave")
  public String ask(String conversation) {
    var terms = LeaveTerms.of(conversation).withLasts(Duration.ofHours(1));
    return leaves().ask(terms).code();
  }

  /** What became of it: the leave's id once it is given, which every other call names. */
  @Get("/assistant/leaves/{code}")
  public String outcome(String code) {
    return switch (leaves().outcome(code)) {
      case LeaveOutcome.Given given -> given.leave();
      case LeaveOutcome.Open open -> "not answered yet";
      case LeaveOutcome.Declined declined -> "declined";
      case LeaveOutcome.Lapsed lapsed -> "nobody answered in time";
    };
  }

  /** Reads the person's orders from another service, as the person. */
  @Get("/assistant/orders/{leave}")
  public String orders(String leave) {
    try {
      return leaves().acting(leave).service("orders").getText("/customer/orders");
    } catch (LeaveRefused refused) {
      throw new ProblemException(refused.problem()); // the person ended it, say
    }
  }

  /** Ends the leave when the conversation is over. */
  @Post("/assistant/leaves/{leave}/end")
  public Done end(String leave) {
    leaves().end(leave);
    return Done.done();
  }
}
// docs:end acting-leaves
