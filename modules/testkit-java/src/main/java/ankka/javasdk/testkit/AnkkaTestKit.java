package ankka.javasdk.testkit;

import ankka.javasdk.mcp.ClientKeys;
import ankka.javasdk.grpc.GrpcClients;
import ankka.javasdk.secret.SecretStore;
import ankka.javasdk.storage.BucketExposure;
import ankka.javasdk.storage.ObjectStorage;
import ankka.javasdk.timer.Timers;
import ankka.javasdk.ServiceBuilder;
import ankka.javasdk.client.ComponentClient;
import ankka.javasdk.client.ViewClient;
import ankka.javasdk.http.Acting;
import ankka.javasdk.http.Caller;
import ankka.javasdk.http.Principal;
import ankka.javasdk.leaves.ServiceRef;
import ankka.javasdk.testkit.bridge.InstallationsKit;
import ankka.javasdk.testkit.bridge.ServiceKit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;

/**
 * The whole service, started against a throwaway database of its own and ready before it is
 * returned: its endpoints on {@code 127.0.0.1} and a free port, its components called as another
 * component would call them. {@link #restartService()} drops everything held in memory, so a test
 * proves what was recorded rather than what was cached.
 *
 * <pre>{@code
 * try (var kit = AnkkaTestKit.start(Main.service())) {
 *   kit.componentClient().forEventSourcedEntity("c1").call(ShoppingCart::addItem).invoke(item);
 * }
 * }</pre>
 */
public final class AnkkaTestKit implements AutoCloseable {

  private final ServiceKit kit;

  AnkkaTestKit(ServiceKit kit) {
    this.kit = kit;
  }

  public static AnkkaTestKit start(ServiceBuilder service) {
    return start(service, Settings.defaults());
  }

  public static AnkkaTestKit start(ServiceBuilder service, Settings settings) {
    return new AnkkaTestKit(ServiceKit.start(service, settings));
  }

  /**
   * A group of installations of one service, each on its own database, replicating through
   * the runtime's own transport. Start each with {@link Installations#start}.
   */
  public static Installations installations(String... names) {
    return new Installations(InstallationsKit.of(names));
  }

  /**
   * The header that makes a request to this service arrive as {@code caller}, for testing an
   * ACL that names callers without a cluster. A request without it arrives as {@link
   * Caller.Local}, which every caller-naming ACL admits.
   */
  public Map.Entry<String, String> asCaller(Caller caller) {
    return kit.asCaller(caller);
  }

  /**
   * The header that makes a request arrive signed in as {@code subject} (feature 073), at a route
   * whose ACL admits an issuer's tokens, with no issuer in the test.
   */
  public Map.Entry<String, String> asPerson(String subject) {
    return asPerson(subject, Set.of(), Map.of());
  }

  /** {@link #asPerson(String)} with the roles and claims the person's token would carry. */
  public Map.Entry<String, String> asPerson(
      String subject, Set<String> roles, Map<String, String> claims) {
    return asPerson(
        new Principal(
            subject,
            Optional.empty(),
            Optional.empty(),
            false,
            roles,
            claims,
            Optional.of("ankka")));
  }

  /** {@link #asPerson(String)} as {@code principal}, whole. */
  public Map.Entry<String, String> asPerson(Principal principal) {
    return kit.asPrincipal(principal);
  }

  /**
   * The header that makes a request arrive from {@code service} of {@code project}, acting for
   * {@code person} under a read-only leave whose reference is {@code reference} (feature 073). The
   * route answers it as it would in a cluster: the leave opens a {@code GET} route and one marked
   * {@code @OnlyReads}.
   */
  public Map.Entry<String, String> asActing(
      String person, String project, String service, String reference) {
    return asPerson(
        new Principal(
            person,
            Optional.empty(),
            Optional.empty(),
            false,
            Set.of(),
            Map.of(),
            Optional.of("ankka"),
            Optional.of(new Acting(project, service, "leave-" + reference, reference))));
  }

  /**
   * {@link #asActing(String, String, String, String)} under a leave that allows changes at {@code
   * changesAt} (feature 074). A route marked {@code @ChangesForPerson} admits it when the service
   * under test, {@link #serviceRef()}, is one of them; no route does when it is not.
   */
  public Map.Entry<String, String> asActing(
      String person,
      String project,
      String service,
      String reference,
      List<ServiceRef> changesAt) {
    return asPerson(
        new Principal(
            person,
            Optional.empty(),
            Optional.empty(),
            false,
            Set.of(),
            Map.of(),
            Optional.of("ankka"),
            Optional.of(
                new Acting(
                    project,
                    service,
                    "leave-" + reference,
                    reference,
                    Acting.CHANGE,
                    changesAt))));
  }

  /** Which service the one under test is, as a leave that allows changes names it. */
  public ServiceRef serviceRef() {
    return kit.serviceRef();
  }

  /**
   * Whoever answers for a person when the service asks to act as them (feature 073): the desk that
   * stands in for the control plane, in the test's hands. Kept across {@link #restartService()}.
   */
  public TestLeaves leaves() {
    return new TestLeaves(kit);
  }

  /** Opens a socket to {@code path}; throws {@link TestSocket.Refused} when it is refused. */
  public TestSocket socket(String path) {
    return socket(path, Map.of(), List.of());
  }

  /** {@link #socket(String)} with headers on the opening request and subprotocols offered. */
  public TestSocket socket(String path, Map<String, String> headers, List<String> subprotocols) {
    return new TestSocket(kit.socket(path, headers, subprotocols));
  }

  /**
   * The service's components, called as another component would call them. The client follows the
   * service across {@link #restartService()}: one taken before a restart calls the service started
   * by it.
   */
  public ComponentClient componentClient() {
    return kit.componentClient();
  }

  /** Queries of the service's views. */
  public ViewClient viewClient() {
    return kit.viewClient();
  }

  /** Where the service's endpoints are served. Throws when it serves none. */
  public URI http() {
    return kit.http();
  }

  /** A client for {@link #http()}. */
  public HttpClient httpClient() {
    return kit.httpClient();
  }

  /** Where the service's gRPC endpoints are served, as {@code host:port}. Throws when none. */
  public String grpcAddress() {
    return kit.grpcAddress();
  }

  /** The service's gRPC clients, when it asked for them with {@code withGrpcClients()}. */
  public GrpcClients grpcClients() {
    return kit.grpcClients();
  }

  /** Stops the service and starts it again on the same database. */
  public void restartService() {
    kit.restartService();
  }

  /**
   * Stops the service and starts {@code service} on the same database, as a later version of it, or
   * the same service written in another language, would start on what this one recorded.
   */
  public void restartService(ServiceBuilder service) {
    kit.restartService(service);
  }

  /** The service's timers; refused when it registers no timed action. */
  public Timers timers() {
    return kit.timers();
  }

  /**
   * What the service's consumers published to {@code topic}, oldest first. The kit holds a broker
   * in memory, so a consumer that publishes runs without one.
   */
  public java.util.List<Published> published(String topic) {
    return kit.published(topic);
  }

  /**
   * Puts a message about {@code subject} on {@code topic}, as another service would: the payload's
   * bytes as they are, valid or not. The components that read the topic are handed it, and {@link
   * #published(String)} lists it beside what the service published. The kit's broker is new after
   * {@link #restartService()}, and holds nothing from before.
   */
  public void publish(String topic, String subject, byte[] payload) {
    publish(topic, subject, payload, Map.of());
  }

  /** The same, with the message's other headers: {@code ce-type}, say. */
  public void publish(String topic, String subject, byte[] payload, Map<String, String> metadata) {
    kit.publish(topic, subject, payload, metadata);
  }

  /** What the service's timers did: each run of a timer, and a timer as the database holds it. */
  public TimerRuns timerRuns() {
    return new TimerRuns(kit.timerRuns());
  }

  /** The service's client keys, as its handlers reach them: a test issues a key with it. */
  public ClientKeys clientKeys() {
    return kit.clientKeys();
  }

  /** The service's secret store, kept in its database under the kit's secret key. */
  public SecretStore secrets() {
    return kit.secrets();
  }

  /** The service's buckets, kept in memory by the kit. */
  public ObjectStorage storage() {
    return kit.storage();
  }

  /**
   * Declares a named bucket in the kit's store, as a descriptor's {@code buckets} would, once the
   * service has started; it is kept across {@link #restartService()}. Refused with {@link
   * Settings#withStorageFromEnvironment()}, where the store is not the kit's.
   */
  public void declareBucket(String name, BucketExposure exposure) {
    kit.declareBucket(name, exposure);
  }

  /**
   * Runs {@code assertion} until it passes or {@code within} has passed, then fails with its last
   * failure. Retry on the value that changes; assert the identity that does not.
   */
  public void eventually(Duration within, Runnable assertion) {
    kit.eventually(within, assertion);
  }

  /** The stand-in named in {@link Settings#withScriptedService(String)}. */
  public ScriptedService service(String name) {
    return kit.service(name);
  }

  /**
   * Erases {@code subject} (feature 042): its subject key is destroyed at once, every personal field
   * of it reads as erased, and the service is sent the notice. Answers the erasure's sequence. The
   * same as {@code keyring().erase(subject)}.
   */
  public long erase(String subject) {
    return kit.erase(subject);
  }

  /**
   * The keyring the service's personal fields are sealed with (feature 042): erase a data subject,
   * or start and end an outage.
   */
  public TestKeyring keyring() {
    return new TestKeyring(kit);
  }

  /**
   * Fails, naming the table and column, when any of {@code values} is held anywhere in the service's
   * database in plain, base64 (standard and URL-safe, unpadded) or lower-case hex: what a personal
   * field must never be. The Scala kit's rules, the same function.
   */
  public void assertNoPersonalValue(String... values) {
    kit.assertNoPersonalValue(java.util.List.of(values));
  }

  /** The kit's bridge, for the platform's own tests in this package. */
  ServiceKit bridge() {
    return kit;
  }

  /**
   * Fails, listing each answer, body and query parameter read that the service's OpenAPI document
   * does not allow, when the kit was started with {@link Settings#heldToDocument()} (feature 067).
   * {@link #close()} calls it too.
   */
  public void assertHeldToDocument() {
    kit.assertHeldToDocument();
  }

  /** What the service did that its OpenAPI document does not allow, each a sentence. */
  public java.util.List<String> documentViolations() {
    return kit.documentViolations();
  }

  /** Stops the service; under {@link Settings#heldToDocument()}, then fails on any violation. */
  @Override
  public void close() {
    kit.close();
  }
}
