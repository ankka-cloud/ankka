package ankka.javasdk.testkit.docs;

import ankka.agent.javasdk.AgentClients;
import ankka.javasdk.annotations.Sse;
import ankka.javasdk.client.Publishers;
import ankka.javasdk.http.Acl;
import ankka.javasdk.http.HttpEndpoint;
import ankka.javasdk.http.SseEvent;
import ankka.javasdk.testkit.kinds.CartAnswerer;
import java.util.concurrent.Flow;

/** Watches an answerer instance over server-sent events. */
public class AnswererRoutes extends HttpEndpoint {

  @Override
  protected Acl acl() {
    return Acl.allowAll();
  }

  // docs:start notifications
  /**
   * What an answerer instance does, as it happens, as server-sent events. Each event's data is the
   * notification's JSON, as a JSON string, as every event's data is, so a reader parses the field
   * and then the notification. Watching keeps the instance in memory while the stream is open.
   */
  @Sse("/answerer/{instanceId}/notifications")
  public Flow.Publisher<SseEvent> notifications(String instanceId) {
    var notifications =
        AgentClients.forAutonomousAgent(componentClient(), CartAnswerer.class, instanceId)
            .notifications();
    return Publishers.map(notifications, notification -> SseEvent.text(notification.json()));
  }
  // docs:end notifications
}
