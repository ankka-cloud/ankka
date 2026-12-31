package shoppingcart.kotlin.samples

// docs:start log-capturing
import ankka.javasdk.testkit.LogCapturing
// docs:end log-capturing
// docs:start log-capturing
import org.junit.jupiter.api.extension.ExtendWith
// docs:end log-capturing
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertFalse

// docs:start log-capturing

@ExtendWith(LogCapturing::class)
class QuietCartTest {
    // docs:end log-capturing
    @Test
    fun `a passing test's log is not printed`() {
        val printed = ByteArrayOutputStream()
        val before = System.out
        System.setOut(PrintStream(printed))
        try {
            LoggerFactory.getLogger("quiet").warn("held back")
        } finally {
            System.setOut(before)
        }
        assertFalse("held back" in printed.toString())
    }
}
