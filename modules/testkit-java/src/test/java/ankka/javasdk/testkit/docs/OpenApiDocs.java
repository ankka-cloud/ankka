package ankka.javasdk.testkit.docs;

import static java.nio.charset.StandardCharsets.UTF_8;

import ankka.javasdk.Ankka;
import ankka.javasdk.ServiceBuilder;
import ankka.javasdk.annotations.EventShape;
import ankka.javasdk.annotations.Get;
import ankka.javasdk.annotations.Header;
import ankka.javasdk.annotations.NeedsToken;
import ankka.javasdk.annotations.Post;
import ankka.javasdk.annotations.ReadsHeader;
import ankka.javasdk.annotations.Refuses;
import ankka.javasdk.annotations.Sse;
import ankka.javasdk.annotations.Summary;
import ankka.javasdk.codec.RecordCodec;
import ankka.javasdk.http.Acl;
import ankka.javasdk.http.AuthDecision;
import ankka.javasdk.http.HttpEndpoint;
import ankka.javasdk.http.Problem;
import ankka.javasdk.http.ProblemException;
import ankka.javasdk.http.SseEvent;
import ankka.javasdk.testkit.AnkkaTestKit;
import ankka.javasdk.testkit.Settings;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.stream.Stream;

/** The Java samples of the OpenAPI page: a service that serves its document, and a kit held to it. */
public final class OpenApiDocs {

  private OpenApiDocs() {}

  /** A greeting by name; a name nobody has is refused. */
  public static class Greetings extends HttpEndpoint {
    @Override
    protected Acl acl() {
      return Acl.allowAll();
    }

    @Get("/greetings/{name}")
    @Summary("A greeting for one name")
    @Refuses(status = 404, reason = "nobody has that name")
    public String greet(String name) {
      if (name.equals("nobody")) throw new ProblemException(Problem.notFound("nobody"));
      return "hello, " + name;
    }
  }

  public record ParcelMoved(String parcelId, String place) {}

  // docs:start headers-events
  // The ACL is a function of the service's own, which the document cannot read; @NeedsToken says it.
  @NeedsToken
  public static class Parcels extends HttpEndpoint {
    @Override
    protected Acl acl() {
      return Acl.authenticate(request -> AuthDecision.unauthenticated("Bearer"));
    }

    @Sse("/parcels/{parcelId}/events")
    @EventShape(ParcelMoved.class)
    public Stream<SseEvent> events(String parcelId) {
      var moved = RecordCodec.forType(ParcelMoved.class).toBytes(new ParcelMoved(parcelId, "depot"));
      return Stream.of(SseEvent.named("moved", new String(moved, UTF_8)));
    }

    // A header bound to a parameter is in the document already.
    @Post("/parcels/{parcelId}/return")
    public String giveBack(String parcelId, @Header("Idempotency-Key") String key) {
      return parcelId + " is on its way back (" + key + ")";
    }

    // One the handler reads from the request is named.
    @Get("/parcels/{parcelId}")
    @ReadsHeader(name = "X-Units")
    public String weight(String parcelId) {
      return request().header("X-Units").orElse("kg");
    }
  }
  // docs:end headers-events

  // docs:start served
  public static ServiceBuilder service() {
    return Ankka.service("greetings")
        .withEndpoint(Greetings.class)
        // GET /_ankka/openapi.json, answered to the callers this ACL admits.
        .withOpenApi(Acl.allowAll());
  }
  // docs:end served

  /** The served document's body. */
  public static String document() throws Exception {
    try (var kit = AnkkaTestKit.start(service())) {
      return get(kit, "/_ankka/openapi.json").body();
    }
  }

  // docs:start held
  /** Two calls of a test, each answer checked against the service's document. */
  public static void held() throws Exception {
    // close() fails, listing every answer the document does not allow.
    try (var kit = AnkkaTestKit.start(service(), Settings.defaults().heldToDocument())) {
      get(kit, "/greetings/ada");
      get(kit, "/greetings/nobody"); // 404, which the route's @Refuses names
    }
  }
  // docs:end held

  private static HttpResponse<String> get(AnkkaTestKit kit, String path) throws Exception {
    return kit.httpClient()
        .send(
            HttpRequest.newBuilder(kit.http().resolve(path)).GET().build(),
            HttpResponse.BodyHandlers.ofString());
  }
}
