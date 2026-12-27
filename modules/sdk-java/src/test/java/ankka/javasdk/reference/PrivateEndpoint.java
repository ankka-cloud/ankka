package ankka.javasdk.reference;

import ankka.javasdk.annotations.Body;
import ankka.javasdk.annotations.ChangesForPerson;
import ankka.javasdk.annotations.Get;
import ankka.javasdk.annotations.OnlyReads;
import ankka.javasdk.annotations.Post;
import ankka.javasdk.annotations.RefusesActingServices;
import ankka.javasdk.annotations.Socket;
import ankka.javasdk.http.Acl;
import ankka.javasdk.http.HttpEndpoint;
import ankka.javasdk.http.Principal;
import ankka.javasdk.http.Problem;
import ankka.javasdk.http.ProblemException;
import ankka.javasdk.http.WebSocket;
import ankka.javasdk.leaves.LeaveOutcome;
import ankka.javasdk.leaves.LeaveRefused;
import ankka.javasdk.leaves.LeaveTerms;
import ankka.javasdk.leaves.ServiceRef;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** Admits only a verified token from the suite's test issuer, and says what its principal carried. */
public class PrivateEndpoint extends HttpEndpoint {

  @Override
  protected Acl acl() {
    return JavaReference.authenticated();
  }

  private Principal who() {
    return principal().orElseThrow(() -> new IllegalStateException("no principal"));
  }

  @Get("/private/")
  public String root() {
    return "private";
  }

  @Get("/private/me")
  public String me() {
    var p = who();
    return "{\"subject\":"
        + Wire.quoted(p.subject())
        + ",\"roles\":"
        + Wire.sortedArray(p.roles())
        + ",\"tier\":"
        + Wire.quotedOrNull(p.claims().get("tier"))
        + ",\"issuer\":"
        + Wire.quotedOrNull(p.issuer().orElse(null))
        + "}";
  }

  // A service acting for the person, under a leave of theirs (feature 073): who it is, beside the
  // principal, and nothing when the person sent their own token.
  @Get("/private/acting")
  public String acting() {
    var p = who();
    var acting =
        p.acting()
            .map(
                a ->
                    "{\"project\":"
                        + Wire.quoted(a.project())
                        + ",\"service\":"
                        + Wire.quoted(a.service())
                        + ",\"leave\":"
                        + Wire.quoted(a.leave())
                        + ",\"reference\":"
                        + Wire.quoted(a.reference())
                        + ",\"allows\":"
                        + Wire.quoted(a.allows())
                        // Under a leave that allows changes, where it allows them (feature 074).
                        + ",\"allowsChanges\":"
                        + a.allowsChanges()
                        + ",\"services\":"
                        + services(a.services())
                        + "}")
            .orElse("null");
    return "{\"subject\":" + Wire.quoted(p.subject()) + ",\"acting\":" + acting + "}";
  }

  // Answered to the person and to nobody acting for them.
  @Get("/private/mine")
  @RefusesActingServices
  public String mine() {
    return "mine";
  }

  // A read-only leave opens a GET, and a route of another method only when its author says so.
  @Post("/private/orders")
  public String place() {
    return "placed";
  }

  @Post("/private/orders/search")
  @OnlyReads
  public String search() {
    return "found";
  }

  // Marked by its author, though it records that the order was viewed.
  @Post("/private/orders/{id}/viewed")
  @OnlyReads
  public String viewed(String id) {
    return componentClient()
        .forEventSourcedEntity(id)
        .call(ConformanceEntity::record)
        .invoke("viewed");
  }

  // Opened by a leave that allows changes here, because its author marked it; the other is not.
  @Post("/private/changes")
  @ChangesForPerson
  public String change() {
    return "changed";
  }

  @Post("/private/settings")
  public String set() {
    return "set";
  }

  // Acting for a person: the service asks for their leave, learns what became of the request, and
  // calls another service under it. A refusal is a 409 in the control plane's words.
  @Post("/private/leaves")
  public String ask(@Body String reference) {
    return leave(
        () -> "{\"code\":" + Wire.quoted(leaves().ask(LeaveTerms.of(reference)).code()) + "}");
  }

  // The same, to change what the person may at one service and nowhere else.
  @Post("/private/leaves/changing")
  public String askChanging(@Body String reference) {
    var at =
        ServiceRef.of(request().requiredQuery("project"), request().requiredQuery("service"));
    var terms = LeaveTerms.changing(List.of(at), reference);
    return leave(() -> "{\"code\":" + Wire.quoted(leaves().ask(terms).code()) + "}");
  }

  @Get("/private/leaves/requests/{code}")
  public String outcome(String code) {
    return leave(
        () ->
            switch (leaves().outcome(code)) {
              case LeaveOutcome.Open o -> state("open");
              case LeaveOutcome.Declined d -> state("declined");
              case LeaveOutcome.Lapsed l -> state("lapsed");
              case LeaveOutcome.Given g ->
                  "{\"state\":\"given\",\"leave\":"
                      + Wire.quoted(g.leave())
                      + ",\"person\":"
                      + Wire.quoted(g.person().subject())
                      + ",\"boundMillis\":"
                      + g.bound().toEpochMilli()
                      + ",\"allows\":"
                      + Wire.quoted(g.allows())
                      + ",\"services\":"
                      + services(g.services())
                      + "}";
            });
  }

  @Post("/private/leaves/{leave}/token")
  public String token(String leave) {
    return leave(() -> "{\"token\":" + Wire.quoted(leaves().token(leave).value()) + "}");
  }

  @Post("/private/leaves/{leave}/call")
  public String call(String leave) {
    var service = request().requiredQuery("service");
    var path = request().requiredQuery("path");
    return leave(() -> leaves().acting(leave).service(service).getText(path));
  }

  @Post("/private/leaves/{leave}/change")
  public String changeUnder(String leave) {
    var service = request().requiredQuery("service");
    var path = request().requiredQuery("path");
    return leave(() -> leaves().acting(leave).service(service).request("POST", path, null, null).text());
  }

  // How often each service the leave names answered and refused a change under it.
  @Get("/private/leaves/{leave}/changes")
  public String changes(String leave) {
    return leave(
        () ->
            leaves().changes(leave).services().stream()
                .map(
                    s ->
                        "{\"service\":"
                            + Wire.quoted(s.service().toString())
                            + ",\"answered\":"
                            + s.answered()
                            + ",\"refused\":"
                            + s.refused()
                            + "}")
                .collect(Collectors.joining(",", "[", "]")));
  }

  @Post("/private/leaves/{leave}/end")
  public String end(String leave) {
    return leave(
        () -> {
          leaves().end(leave);
          return "ended";
        });
  }

  private static String leave(Supplier<String> work) {
    try {
      return work.get();
    } catch (LeaveRefused refused) {
      throw new ProblemException(Problem.conflict(refused.reason()));
    }
  }

  private static String services(List<ServiceRef> services) {
    return services.stream()
        .map(s -> Wire.quoted(s.toString()))
        .collect(Collectors.joining(",", "[", "]"));
  }

  private static String state(String state) {
    return "{\"state\":"
        + Wire.quoted(state)
        + ",\"leave\":null,\"person\":null,\"boundMillis\":null,\"allows\":null,\"services\":[]}";
  }

  // The principal and the caller, sent once when the socket opens.
  @Socket("/private/socket")
  public void socket(WebSocket socket) {
    var p = who();
    ConformanceEndpoint.SOCKET_LOG.add("private:" + p.subject());
    socket.send(
        "{\"subject\":"
            + Wire.quoted(p.subject())
            + ",\"roles\":"
            + Wire.sortedArray(p.roles())
            + ",\"caller\":"
            + Wire.quoted(Wire.callerWord(caller()))
            + "}");
    while (socket.receive().isPresent()) {}
  }
}
