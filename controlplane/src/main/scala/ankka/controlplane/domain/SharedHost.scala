package ankka.controlplane.domain

import java.time.Instant

/** The installation's shared database host, as what was asked of it (feature 071). */
final case class SharedHost(
    restores: Vector[SharedRestore] = Vector.empty,
    /** The line of history its projects are on: the host it began as, or a restore's. */
    line: String = SharedHost.First,
    switches: Vector[SharedSwitch] = Vector.empty
)

object SharedHost:
  /** The host the installation began with, which a project's own database is named for too. */
  val First: String = ankka.crd.Recovery.ProjectDatabase

final case class SharedRestore(
    name: String,
    line: String,
    targetTime: Instant,
    requestedBy: Option[Actor] = None,
    requestedAt: Option[Instant] = None
)

final case class SharedSwitch(
    from: String,
    to: String,
    by: Option[Actor] = None,
    at: Option[Instant] = None
)

enum SharedHostEvent:
  case SharedRestoreRequested(
      name: String,
      line: String,
      targetTime: Instant,
      actor: Option[Actor] = None,
      at: Option[Instant] = None
  )
  case SharedHostSwitched(
      from: String,
      to: String,
      actor: Option[Actor] = None,
      at: Option[Instant] = None
  )
