package ankka.agent.javasdk;

/**
 * What answers judgments: a System One model that writes no text. The platform's are made by {@link
 * JudgmentProviders}; a service can write its own by implementing this. Named once, on the module
 * or on one judgment.
 */
public interface JudgmentProvider {

  /** The name the provider is known by in logs and errors. */
  String name();

  /** The model this provider is configured to ask. */
  String modelName();

  /**
   * Answers every question in the request: one {@link Answers answer} for each, and no other.
   *
   * <p>It is called on a virtual thread, so it may block. It should give up by {@code
   * request.timeout()}: the platform stops waiting then whether it has or not, and does not
   * interrupt it. Anything it throws fails the judgment as a provider's outage does, and a {@code
   * java.net.http.HttpTimeoutException} or {@code java.util.concurrent.TimeoutException} fails it as
   * a timeout.
   */
  Judgment judge(JudgmentRequest request) throws Exception;
}
