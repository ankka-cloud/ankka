package ankka.javasdk.http;

import ankka.javasdk.codec.ContentType;
import ankka.javasdk.codec.Serializer;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * One server-sent event of an {@code @Sse} route. Its data is JSON on one line: {@link #text}
 * encodes a string as JSON, so a leading space or a newline in it survives the protocol; {@link
 * #json} writes a value, and {@link #named} carries JSON the caller wrote.
 */
public final class SseEvent {

  private final String name;
  private final String text;
  private final String json;

  private SseEvent(String name, String text, String json) {
    this.name = name;
    this.text = text;
    this.json = json;
  }

  /** An unnamed event carrying {@code value}, sent as a JSON string. */
  public static SseEvent text(String value) {
    return new SseEvent(null, value, null);
  }

  /** A named event whose data is JSON already; the name and the JSON are each one line. */
  public static SseEvent named(String name, String json) {
    if (name == null || name.isEmpty() || name.contains("\n") || name.contains("\r"))
      throw new IllegalArgumentException("an event name must be one non-empty line, not '" + name + "'");
    if (json.contains("\n") || json.contains("\r"))
      throw new IllegalArgumentException("event '" + name + "': its data must be JSON on one line");
    return new SseEvent(name, null, json);
  }

  /**
   * A named event whose data is {@code value} as the SDK's own JSON of its class: a record, a sealed
   * interface's case or an enum. A value written as text, such as a string, is refused.
   */
  public static SseEvent json(String name, Object value) {
    @SuppressWarnings("unchecked")
    Serializer<Object> serializer = (Serializer<Object>) Serializer.of(value.getClass());
    if (serializer.contentType() != ContentType.JSON)
      throw new IllegalArgumentException(
          "event '" + name + "': " + value.getClass().getSimpleName() + " is not written as JSON");
    return named(name, new String(serializer.toBytes(value), StandardCharsets.UTF_8));
  }

  public Optional<String> name() {
    return Optional.ofNullable(name);
  }

  /** The text of an unnamed event, before it is encoded. */
  public Optional<String> text() {
    return Optional.ofNullable(text);
  }

  /** The JSON of a named event. */
  public Optional<String> json() {
    return Optional.ofNullable(json);
  }
}
