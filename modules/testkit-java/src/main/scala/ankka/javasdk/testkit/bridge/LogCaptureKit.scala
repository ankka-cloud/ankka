package ankka.javasdk.testkit.bridge

import ankka.testkit.LogCapture

/** The Scala kit's log capture, one per JVM, as the Java kit's JUnit extension reaches it. */
object LogCaptureKit:
  def start(): Unit               = LogCapture.start()
  def stop(): Unit                = LogCapture.stop()
  def discard(): Unit             = LogCapture.discard()
  def print(header: String): Unit = LogCapture.print(header)
