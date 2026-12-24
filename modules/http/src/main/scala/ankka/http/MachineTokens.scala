package ankka.http

import java.net.URI
import java.nio.file.Path
import java.security.PublicKey
import java.time.{Clock, Duration}

/**
 * A machine's token (feature 040): one the platform signed (`PlatformTokens` says what is checked)
 * whose `sub` is `machine:<organization>/<name>`. A request through the gateway carrying a valid
 * one is `Caller.Machine(organization, name)`; with none, an expired one, or any other issuer's, it
 * is the gateway still.
 */
final class MachineTokens private[ankka] (private[ankka] val platform: PlatformTokens):

  def issuer: String = platform.issuer

  /** Fetches the keys now, off the calling thread's way: what a server does when it starts. */
  def start(): Unit = platform.start()

  /** The keys held, by `kid`: for a test, and for what a refusal names. */
  def held: Set[String] = platform.held

  /** The issuer a token says it is from, read without verifying anything. */
  def issuerOf(token: String): Option[String] = platform.issuerOf(token)

  /** The machine a token proves, or why it proves none. */
  def verify(token: String): Either[String, Caller] =
    platform.verify(token).flatMap { claims =>
      Caller.decode(claims.sub) match
        case Some(m: Caller.Machine) => Right(m)
        case _                       => Left(s"subject '${claims.sub}' is not a machine")
    }

object MachineTokens:

  /** The audience every machine token names. */
  val Audience: String = PlatformTokens.Audience

  /** How far a clock may be from the control plane's. */
  val Skew: Duration = PlatformTokens.Skew

  /** The least time between two fetches of the keys that a token's unknown `kid` asks for. */
  val RefetchAfter: Duration = PlatformTokens.RefetchAfter

  /**
   * The file, beside the project's declarations, in which the platform says where tokens come from.
   */
  val FileName: String = PlatformTokens.FileName

  /** The RSA keys of a JWKS document, by `kid`; any other key is skipped. */
  def keysOf(jwks: String): Map[String, PublicKey] = PlatformTokens.keysOf(jwks)

  /** A verifier holding `keys` and fetching nothing: for tests. */
  def withKeys(
      issuer: String,
      keys: Map[String, PublicKey],
      clock: Clock = Clock.systemUTC()
  ): MachineTokens = MachineTokens(PlatformTokens.withKeys(issuer, keys, clock))

  /** A verifier reading the keys at `jwksUrl`; see `PlatformTokens.fetching`. */
  def fetching(
      issuer: String,
      jwksUrl: URI,
      ca: Option[Path],
      clock: Clock = Clock.systemUTC()
  ): MachineTokens = MachineTokens(PlatformTokens.fetching(issuer, jwksUrl, ca, clock))

  /** The verifier the configuration names, or none; see `PlatformTokens.fromConfig`. */
  def fromConfig(
      config: com.typesafe.config.Config,
      tlsDirectory: Option[Path]
  ): Option[MachineTokens] = PlatformTokens.fromConfig(config, tlsDirectory).map(MachineTokens(_))
