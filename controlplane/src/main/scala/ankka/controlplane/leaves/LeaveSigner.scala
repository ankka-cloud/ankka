package ankka.controlplane.leaves

import ankka.controlplane.api.LeaveToken
import ankka.controlplane.auth.{MachineKeys, MachineSettings}
import ankka.http.Caller
import com.github.plokhotnyuk.jsoniter_scala.core.{JsonValueCodec, writeToString}
import com.github.plokhotnyuk.jsoniter_scala.macros.{CodecMakerConfig, JsonCodecMaker, named}

import java.security.SecureRandom
import java.time.{Clock, Duration}

/**
 * Signs a token under a leave (feature 073, contracts/token.md), with the keys machine tokens are
 * signed with. It names the person as its subject and the acting service as its actor, and carries
 * no email and no role.
 */
final class LeaveSigner(keys: MachineKeys, settings: MachineSettings, clock: Clock):
  import LeaveSigner.*

  /** A token under a leave that stands. Asking whether it does is the caller's, first. */
  def issue(leave: Leave): LeaveToken =
    val person = leave.person.getOrElse(throw IllegalArgumentException("a leave nobody gave"))
    val now    = clock.instant().getEpochSecond
    // Never past the leave's own bound, whatever is left of it.
    val expires =
      leave.bound.fold(now + Lifetime.toSeconds)(_.getEpochSecond.min(now + Lifetime.toSeconds))
    val id = Array.ofDim[Byte](16)
    random.nextBytes(id)
    val claims = Claims(
      iss = settings.issuer,
      sub = person.subject,
      aud = Vector("ankka"),
      iat = now,
      nbf = now,
      exp = expires,
      jti = id.map(b => f"${b & 0xff}%02x").mkString,
      typ = "Bearer",
      name = person.display,
      act = Actor(Caller.encode(Caller.Service(leave.service.project, leave.service.name))),
      leave = Claim(
        leave.id,
        leave.terms.reference,
        leave.terms.allows,
        leave.terms.organizations,
        person.issuer
      )
    )
    LeaveToken(keys.sign(writeToString(claims)), java.time.Instant.ofEpochSecond(expires))

object LeaveSigner:

  /** How long a token lives. An ended leave's last token is admitted no longer than this. */
  val Lifetime: Duration = Duration.ofMinutes(5)

  private val random = new SecureRandom()

  private final case class Actor(sub: String)

  private final case class Claim(
      id: String,
      reference: String,
      allows: String,
      organizations: Option[Vector[String]],
      issuer: String
  )

  private final case class Claims(
      iss: String,
      sub: String,
      aud: Vector[String],
      iat: Long,
      nbf: Long,
      exp: Long,
      jti: String,
      typ: String,
      name: Option[String],
      act: Actor,
      @named("ankka_leave") leave: Claim
  )

  private given JsonValueCodec[Claims] = JsonCodecMaker.make(CodecMakerConfig)
