package ankka.javasdk.testkit;

import ankka.javasdk.testkit.bridge.LogCaptureKit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.opentest4j.TestAbortedException;

/**
 * Keeps a JUnit test class's log quiet unless something fails: {@code
 * @ExtendWith(LogCapturing.class)}.
 *
 * <p>While the class runs, everything logged through logback's root logger is held in memory. A
 * test that passes, or is skipped by an assumption, discards what was logged since the previous
 * test finished; a test that fails, its {@code @BeforeEach} included, prints it under a header
 * naming the test. A class whose {@code @BeforeAll} fails prints what its setup logged. {@code
 * ANKKA_TEST_LOGS=all}, or {@code -Dankka.test.logs=all} on the test JVM, turns capture off.
 *
 * <p>Capture is one per JVM, as logback's root logger is, so test classes that JUnit runs at the
 * same time in one JVM must not use it. It needs JUnit Jupiter, which this kit does not bring.
 */
public final class LogCapturing implements BeforeAllCallback, AfterEachCallback, AfterAllCallback {

  // A nested class inherits this instance, and its end is not the end of the class around it.
  private final AtomicInteger depth = new AtomicInteger();

  /** For JUnit, which makes the extension. */
  public LogCapturing() {}

  @Override
  public void beforeAll(ExtensionContext context) {
    if (depth.getAndIncrement() == 0) LogCaptureKit.start();
  }

  @Override
  public void afterEach(ExtensionContext context) {
    settle(context);
  }

  @Override
  public void afterAll(ExtensionContext context) {
    settle(context);
    if (depth.decrementAndGet() == 0) LogCaptureKit.stop();
  }

  private static void settle(ExtensionContext context) {
    boolean failed =
        context.getExecutionException().filter(e -> !(e instanceof TestAbortedException)).isPresent();
    if (failed) {
      LogCaptureKit.print(
          context.getRequiredTestClass().getSimpleName() + ": " + context.getDisplayName());
    } else {
      LogCaptureKit.discard();
    }
  }
}
