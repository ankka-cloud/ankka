package ankka.runtime.leaves

import java.nio.charset.StandardCharsets
import java.security.{MessageDigest, SecureRandom}

/**
 * The code a person answers a leave request with (feature 073): eight letters from twenty that
 * spell no word, shown as `WDJB-MJHT`. A leave's id is the digest of its code, so answering by code
 * is one lookup, and nothing the control plane keeps or lists holds the code itself.
 */
private[ankka] object LeaveCodes:

  /** Twenty consonants: no vowel, so no word, and none that is read as a digit. */
  val Alphabet: String = "BCDFGHJKLMNPQRSTVWXZ"
  val Length: Int      = 8

  private val random = new SecureRandom()

  /** A new code, as a person is shown it. */
  def next(): String =
    val letters = Array.fill(Length)(Alphabet.charAt(random.nextInt(Alphabet.length))).mkString
    s"${letters.take(4)}-${letters.drop(4)}"

  /**
   * A code as a person may type it, in the one form it is digested in: letter case, spaces and
   * hyphens say nothing. `None` for a text no code can be.
   */
  def normalised(typed: String): Option[String] =
    val letters = typed.toUpperCase(java.util.Locale.ROOT).filterNot(c => c == '-' || c == ' ')
    Option.when(letters.length == Length && letters.forall(c => Alphabet.indexOf(c.toInt) >= 0))(
      letters
    )

  /** The id of the leave a code names: the lower-case hex SHA-256 of its letters. */
  def leaveOf(typed: String): Option[String] =
    normalised(typed).map { letters =>
      MessageDigest
        .getInstance("SHA-256")
        .digest(letters.getBytes(StandardCharsets.US_ASCII))
        .map(b => f"${b & 0xff}%02x")
        .mkString
    }

  /** Whether `id` can be a leave's id: what a route may look an entity up by. */
  def isLeave(id: String): Boolean =
    id.length == 64 && id.forall(c => (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))
