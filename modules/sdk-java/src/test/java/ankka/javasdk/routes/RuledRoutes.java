package ankka.javasdk.routes;

import ankka.javasdk.Done;
import ankka.javasdk.annotations.*;
import ankka.javasdk.http.Acl;
import ankka.javasdk.http.HttpEndpoint;
import ankka.javasdk.http.SseEvent;
import ankka.javasdk.http.StreamedBody;
import ankka.javasdk.http.WebSocket;
import ankka.javasdk.spi.RouteRegistrar;
import java.util.List;
import java.util.stream.Stream;

/** A closed endpoint whose every kind of route can have a rule of its own. */
public class RuledRoutes extends HttpEndpoint implements RouteRegistrar {

  public static int asked = 0;

  @Override
  protected Acl acl() {
    return Acl.denyAll();
  }

  protected Acl open() {
    asked++;
    return Acl.allowAll();
  }

  @Get("/ruled/closed")
  public Done closed() {
    return Done.done();
  }

  @Get("/ruled/plain")
  @RouteAcl("open")
  public Done plain() {
    return Done.done();
  }

  @Sse("/ruled/events")
  @RouteAcl("open")
  public Stream<SseEvent> events() {
    return Stream.of();
  }

  @Socket("/ruled/socket")
  @RouteAcl("open")
  public void socket(WebSocket socket) {}

  @StreamBody("/ruled/upload")
  @RouteAcl("open")
  public Done upload(StreamedBody body) {
    return Done.done();
  }

  @Override
  public List<Declaration> routes() {
    return List.of(
        new Declaration("GET", "/ruled/coded-closed", null, (r, p, b) -> null),
        new Declaration(
            "GET",
            "/ruled/coded",
            null,
            (r, p, b) -> null,
            List.of(),
            false,
            false,
            false,
            Acl.allowAll()));
  }

  /** The rule may be a method of a class the endpoint extends. */
  public static class Child extends RuledRoutes {
    @Get("/child")
    @RouteAcl("open")
    public Done child() {
      return Done.done();
    }
  }

  /** Every way to name no rule. */
  public static class Broken extends HttpEndpoint {
    @Override
    protected Acl acl() {
      return Acl.allowAll();
    }

    @Get("/missing")
    @RouteAcl("nobody")
    public Done missing() {
      return Done.done();
    }

    @Get("/taking")
    @RouteAcl("taking")
    public Done takes() {
      return Done.done();
    }

    Acl taking(String who) {
      return Acl.allowAll();
    }

    @Get("/other")
    @RouteAcl("text")
    public Done other() {
      return Done.done();
    }

    String text() {
      return "open";
    }

    @RouteAcl("acl")
    public Done unrouted() {
      return Done.done();
    }
  }

  public static class Null extends HttpEndpoint {
    @Override
    protected Acl acl() {
      return Acl.allowAll();
    }

    Acl none() {
      return null;
    }

    @Get("/null")
    @RouteAcl("none")
    public Done get() {
      return Done.done();
    }
  }
}
