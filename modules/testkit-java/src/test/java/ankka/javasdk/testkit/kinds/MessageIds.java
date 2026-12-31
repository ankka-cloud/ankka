package ankka.javasdk.testkit.kinds;

import ankka.javasdk.annotations.ComponentId;
import ankka.javasdk.component.ChangeSource;
import ankka.javasdk.component.Consumer;
import ankka.javasdk.component.Publication;
import ankka.javasdk.effect.ConsumerEffect;
import java.util.Optional;

/** Publishes the id of each message it reads, and nothing for a message with none. */
@ComponentId("message-ids")
public class MessageIds extends Consumer<String, String> {

  @Override
  protected ChangeSource<String> source() {
    return ChangeSource.ofTopic("payments", String.class).fromEarliest();
  }

  @Override
  protected Optional<Publication> publishes() {
    return Optional.of(Publication.to("payment-ids"));
  }

  @Override
  protected ConsumerEffect<String> onChange(String payment) {
    var id = messageContext().metadata().get("ce-id");
    return id == null ? effects().ignore() : effects().publish(id);
  }
}
