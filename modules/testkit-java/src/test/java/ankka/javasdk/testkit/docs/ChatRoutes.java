package ankka.javasdk.testkit.docs;

import ankka.agent.javasdk.AgentClients;
import ankka.javasdk.annotations.Sse;
import ankka.javasdk.client.Publishers;
import ankka.javasdk.http.Acl;
import ankka.javasdk.http.HttpEndpoint;
import ankka.javasdk.http.SseEvent;
import java.util.concurrent.Flow;

/** An agent's stream served as server-sent events. */
public class ChatRoutes extends HttpEndpoint {

  @Override
  protected Acl acl() {
    return Acl.allowAll();
  }

  // docs:start sse
  /** Each token the agent writes, as one event. */
  @Sse("/chat/{session}")
  public Flow.Publisher<SseEvent> chat(String session) {
    var tokens =
        AgentClients.forAgent(componentClient(), session)
            .stream(WeatherAgent::chat, "What is the weather?");
    return Publishers.map(tokens, SseEvent::text);
  }
  // docs:end sse
}
