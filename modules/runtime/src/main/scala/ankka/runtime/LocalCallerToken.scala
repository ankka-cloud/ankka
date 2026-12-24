package ankka.runtime

import java.security.SecureRandom
import java.util.HexFormat

/**
 * The secret by which a request outside a cluster may say who it is from: a test kit's, or a
 * service's to the desk that stands in for the control plane. Random per JVM, or the one
 * `ANKKA_LOCAL_CALLER_TOKEN` gives several processes on one machine. Read by nothing under TLS.
 */
private[ankka] object LocalCallerToken:

  /** The header that names the workload a local request is from: `<token> service:<p>/<s>`. */
  val CallerHeader: String = "X-Ankka-Local-Caller"

  lazy val value: String =
    sys.env
      .get("ANKKA_LOCAL_CALLER_TOKEN")
      .filter(_.nonEmpty)
      .getOrElse {
        val bytes = new Array[Byte](24)
        new SecureRandom().nextBytes(bytes)
        HexFormat.of().formatHex(bytes)
      }
