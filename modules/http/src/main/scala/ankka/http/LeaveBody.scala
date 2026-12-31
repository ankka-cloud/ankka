package ankka.http

import java.io.InputStream
import java.time.Instant

/**
 * A streamed body sent under a leave (feature 074). Its sender decides how long it takes, so a
 * handler that acts on each part as it arrives could be fed changes long after the leave has ended:
 * once the token is over, what arrives is not handed on and the read fails, as `401`.
 */
private[http] final class LeaveBody(
    under: InputStream,
    leave: VerifiedLeave,
    now: () => Instant = () => Instant.now()
) extends InputStream:

  // Asked after the read, which is where the time goes: one that waited past the end hands on
  // nothing. The end of the body is always told, since a slow reader cannot be told from a slow
  // sender here: an end held back is bounded by the time a body may take to arrive.
  private def standing(read: Int): Int =
    if read >= 0 && leave.over(now()) then
      throw HttpProblem.unauthorized(LeaveTokens.EndedWhileSent)
    read

  override def read(): Int = standing(under.read())

  override def read(into: Array[Byte], offset: Int, length: Int): Int =
    standing(under.read(into, offset, length))

  override def available(): Int = under.available()

  override def close(): Unit = under.close()
