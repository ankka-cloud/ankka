package ankka.javasdk.http;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.Flow;
import org.jspecify.annotations.Nullable;

/**
 * A response with a status and headers of the handler's choosing. A handler that returns a plain
 * value answers 200 with it; one that returns {@code Done} answers 204.
 */
public final class Response {

  private final int status;
  private final @Nullable Object body;
  private final Optional<String> contentType;
  private final List<Map.Entry<String, String>> headers;
  private final OptionalLong length;

  private Response(
      int status,
      @Nullable Object body,
      Optional<String> contentType,
      List<Map.Entry<String, String>> headers) {
    this(status, body, contentType, headers, OptionalLong.empty());
  }

  private Response(
      int status,
      @Nullable Object body,
      Optional<String> contentType,
      List<Map.Entry<String, String>> headers,
      OptionalLong length) {
    this.status = status;
    this.body = body;
    this.contentType = contentType;
    this.headers = List.copyOf(headers);
    this.length = length;
  }

  /** 200 with {@code body}, written by its type's serializer. */
  public static Response ok(Object body) {
    return new Response(200, body, Optional.empty(), List.of());
  }

  /** 201 with {@code body}. */
  public static Response created(Object body) {
    return new Response(201, body, Optional.empty(), List.of());
  }

  /** 204, no body. */
  public static Response noContent() {
    return new Response(204, null, Optional.empty(), List.of());
  }

  /** A status and no body. */
  public static Response status(int status) {
    return new Response(status, null, Optional.empty(), List.of());
  }

  /** 200 with an HTML page. */
  public static Response html(String html) {
    return new Response(200, html, Optional.of("text/html; charset=UTF-8"), List.of());
  }

  /** 200 with bytes of the given content type. */
  public static Response bytes(byte[] bytes, String contentType) {
    return new Response(200, bytes.clone(), Optional.of(contentType), List.of());
  }

  /**
   * 200 with a body sent in chunks as {@code body} publishes them, at the client's pace and never
   * held whole. A client that goes away cancels the publisher. The status has been sent by then, so a
   * publisher that fails cuts the body off.
   */
  public static Response stream(Flow.Publisher<byte[]> body, String contentType) {
    return new Response(
        200, Objects.requireNonNull(body, "body"), Optional.of(contentType), List.of());
  }

  /**
   * 200 with {@code length} bytes read from {@code body} as they are sent, never held whole: an
   * object read from a bucket, say. The server closes {@code body} when it is sent or the client
   * goes away, so the handler does not.
   */
  public static Response stream(InputStream body, long length, String contentType) {
    if (length < 0) throw new IllegalArgumentException("a body's length is not " + length);
    return new Response(
        200,
        Objects.requireNonNull(body, "body"),
        Optional.of(contentType),
        List.of(),
        OptionalLong.of(length));
  }

  /** 303 to {@code location}. */
  public static Response redirect(String location) {
    return status(303).header("Location", location);
  }

  /** The problem's status, with its detail. */
  public static Response problem(Problem problem) {
    return new Response(problem.status(), problem, Optional.empty(), List.of());
  }

  /** This response with another status. */
  public Response withStatus(int status) {
    return new Response(status, body, contentType, headers, length);
  }

  /** This response with one more header. */
  public Response header(String name, String value) {
    List<Map.Entry<String, String>> more = new ArrayList<>(headers);
    more.add(Map.entry(name, value));
    return new Response(status, body, contentType, more, length);
  }

  public int statusCode() {
    return status;
  }

  /** The body: a value, or the publisher or the stream it is read from. */
  public Optional<Object> body() {
    return Optional.ofNullable(body);
  }

  public Optional<String> contentType() {
    return contentType;
  }

  /** The length of a body read from a stream. */
  public OptionalLong length() {
    return length;
  }

  public List<Map.Entry<String, String>> headers() {
    return headers;
  }
}
