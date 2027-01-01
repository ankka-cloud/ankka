package ankka.javasdk.testkit.kinds;

import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import ankka.javasdk.testkit.LogCapturing;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** JUnit classes that fail on purpose, which {@code LogCapturingJavaSuite} runs and nothing else. */
public final class CapturedTests {

  private static final Logger LOG = LoggerFactory.getLogger("captured");

  private CapturedTests() {}

  @ExtendWith(LogCapturing.class)
  @TestMethodOrder(MethodOrderer.OrderAnnotation.class)
  public static class Mixed {
    @BeforeEach
    void setUp(TestInfo info) {
      if (info.getDisplayName().startsWith("setup")) {
        LOG.info("from a failed setup");
        fail("setup");
      }
    }

    @Test
    @Order(1)
    void passes() {
      LOG.info("from a pass");
    }

    @Test
    @Order(2)
    void fails() {
      LOG.info("from a failure");
      fail("on purpose");
    }

    @Test
    @Order(3)
    void skips() {
      LOG.info("from a skip");
      assumeTrue(false);
    }

    @Test
    @Order(4)
    void setupFails() {}

    @Nested
    class Inner {
      @Test
      void passes() {
        LOG.info("from a nested pass");
      }
    }

    @Nested
    class Later {
      @Test
      void passes() {
        LOG.info("from a later nested pass");
      }
    }
  }

  @ExtendWith(LogCapturing.class)
  public static class NeverStarts {
    @BeforeAll
    static void setUp() {
      LOG.info("from a failed class");
      fail("on purpose");
    }

    @Test
    void neverRuns() {}
  }
}
