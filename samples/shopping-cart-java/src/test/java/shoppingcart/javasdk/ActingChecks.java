package shoppingcart.javasdk;

import ankka.javasdk.http.Acl;
import ankka.javasdk.leaves.ServiceRef;
import ankka.javasdk.testkit.AnkkaTestKit;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;

/** Requests a test makes as a person, and as a service acting for one. */
public final class ActingChecks {

  private ActingChecks() {}

  /** The rule the orders admit people by, in place of the environment's issuers. */
  public static void admitting(Acl rule) {
    CustomerOrdersEndpoint.rule = () -> rule;
  }

  public static HttpResponse<String> send(
      AnkkaTestKit kit, String method, String path, Map.Entry<String, String> as)
      throws Exception {
    var request =
        HttpRequest.newBuilder(kit.http().resolve(path))
            .method(method, HttpRequest.BodyPublishers.noBody());
    if (as != null) request.header(as.getKey(), as.getValue());
    return kit.httpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static void check(boolean held, HttpResponse<String> answer) {
    if (!held) throw new AssertionError(answer.statusCode() + ": " + answer.body());
  }

  // docs:start acting-kit
  /** The person may do both; the service acting for them may only read. */
  public static void personAndActingService(AnkkaTestKit kit) throws Exception {
    var ada = kit.asPerson("ada");
    var assistant = kit.asActing("ada", "support", "assistant", "chat-7");

    var read = send(kit, "GET", "/customer/orders", assistant);
    check(read.body().equals("the orders of ada, read by support/assistant for chat-7"), read);
    var placed = send(kit, "POST", "/customer/orders", ada);
    check(placed.statusCode() == 200, placed);
    var refused = send(kit, "POST", "/customer/orders", assistant);
    check(refused.statusCode() == 403, refused);
  }

  /** The service asks, the test answers for the person, and the service has its leave. */
  public static String givenLeave(AnkkaTestKit kit) throws Exception {
    var ada = kit.asPerson("ada");
    send(kit, "POST", "/assistant/chat-7/leave", ada);
    var asked = kit.leaves().next();
    kit.leaves().give(asked.code(), "ada");

    var outcome = send(kit, "GET", "/assistant/leaves/" + asked.code(), ada);
    check(outcome.body().equals("given"), outcome);
    return asked.code();
  }
  // docs:end acting-kit

  // docs:start acting-change-test
  /** A leave that allows changes places an order where it names this service, and nowhere else. */
  public static void changingWhereNamed(AnkkaTestKit kit) throws Exception {
    var here = List.of(kit.serviceRef());
    var assistant = kit.asActing("ada", "support", "assistant", "chat-7", here);
    var placed = send(kit, "POST", "/customer/orders", assistant);
    check(placed.body().equals("placed for ada"), placed);

    var elsewhere = List.of(new ServiceRef("shop", "billing"));
    var other = kit.asActing("ada", "support", "assistant", "chat-7", elsewhere);
    var refused = send(kit, "POST", "/customer/orders", other);
    check(refused.statusCode() == 403, refused);
    check(refused.body().contains("the leave does not name this service"), refused);
  }
  // docs:end acting-change-test
}
