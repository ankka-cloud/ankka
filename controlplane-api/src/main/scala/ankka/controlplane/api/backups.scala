package ankka.controlplane.api

import java.time.Instant

/**
 * `GET /projects/{id}/status` (feature 041): whether the project is backed up, each line of
 * history's backups, the project database's instances, its clusters, its restores and its
 * rehearsals. Read live from what the operator last reported, with the project's own settings.
 *
 * @param backedUp
 *   every line archiving, with a base backup, and with a copy outside the failure domain where the
 *   installation requires one
 * @param target
 *   `none` or `object-store`
 */
final case class ProjectStatus(
    id: String,
    backedUp: Boolean,
    target: String,
    lines: Vector[BackupLine] = Vector.empty,
    database: Option[ProjectDatabase] = None,
    detail: Option[String] = None,
    /** The project's database clusters, and which services are on each. */
    clusters: Vector[ProjectCluster] = Vector.empty,
    /** Every restore of the project, oldest first. */
    restores: Vector[RestoreView] = Vector.empty,
    /** The project's latest rehearsal: one that failed is a backup failure (FR-025). */
    rehearsal: Option[RehearsalView] = None
)

/**
 * `GET /installation/restore` (feature 041): whether the control plane is held after its own
 * database was restored, to which moment, and what differs between what it records and what the
 * cluster runs, none of which it changes until a platform administrator releases it.
 */
final case class RestoreHoldStatus(
    held: Boolean,
    restoredAt: Option[Instant] = None,
    targetTime: Option[Instant] = None,
    releasedAt: Option[Instant] = None,
    releasedBy: Option[String] = None,
    services: Vector[ServiceDifference] = Vector.empty,
    /** Projects whose declared topics differ from what the cluster holds. */
    topics: Vector[String] = Vector.empty,
    /** Projects the cluster holds that the restored database does not know. */
    unknownProjects: Vector[String] = Vector.empty,
    /** What was brought back from elsewhere before a release could be made. */
    reconciled: Vector[String] = Vector.empty
)

/** A service whose recorded generation or image is not what the cluster runs. */
final case class ServiceDifference(
    project: String,
    service: String,
    recordedGeneration: Option[Long] = None,
    clusterGeneration: Option[Long] = None,
    recordedImage: Option[String] = None,
    clusterImage: Option[String] = None
)

/** `POST /projects/{id}/backups/credential`: the generation the new credential is issued at. */
final case class CredentialReissued(project: String, generation: Int)

/** `POST /projects/{id}/rehearsals`: a moment to rehearse to, the latest restorable by default. */
final case class RehearsalRequest(moment: Option[Instant] = None, line: Option[String] = None)

/**
 * A rehearsal of a restore: who asked (none for one the project's schedule started), when, to which
 * moment, how it ended — `Running`, `Completed`, `Failed` or `NotRemoved` — how long the restore
 * took, and what each service's database held.
 */
final case class RehearsalView(
    name: String,
    line: String,
    moment: Instant,
    outcome: String,
    requestedBy: Option[String] = None,
    requestedAt: Option[Instant] = None,
    elapsedSeconds: Option[Long] = None,
    detail: Option[String] = None,
    services: Vector[ServiceVerification] = Vector.empty
)

/**
 * One of the project's database clusters: `live`, a `restore`, or `left` once every service has
 * moved off it. The platform removes none of them.
 */
final case class ProjectCluster(
    name: String,
    line: String,
    phase: String,
    services: Vector[String] = Vector.empty,
    since: Option[Instant] = None,
    leftAt: Option[Instant] = None
)

/**
 * `POST /projects/{id}/restores` (feature 041): restore the project's database to `moment`, from
 * the line of history `line`, or the one every service is on when they are all on one.
 */
final case class RestoreRequest(moment: Instant, line: Option[String] = None)

/**
 * A restore: its cluster's `name`, the line and the moment, who asked, and how far it has got —
 * `Restoring`, `Verified`, `Failed` or `InUse` — with what each service's database holds once it is
 * verified.
 */
final case class RestoreView(
    name: String,
    line: String,
    moment: Instant,
    phase: String,
    requestedBy: Option[String] = None,
    requestedAt: Option[Instant] = None,
    reachedAt: Option[Instant] = None,
    services: Vector[ServiceVerification] = Vector.empty,
    detail: Option[String] = None,
    /**
     * What the restore cannot take back, as the project's services say at the moment of reading:
     * every topic they publish to or read with messages newer than the moment, and how far each
     * group has read past it. `notAsked` names the services that could not be asked.
     */
    broker: Vector[TopicDivergence] = Vector.empty,
    notAsked: Vector[String] = Vector.empty,
    note: Option[String] = None,
    /**
     * When each service switched to the restore finished applying the erasure log to its own tables
     * (feature 042): a service still applying it, or not on the restore, is not named.
     */
    erasureReplayedAt: Map[String, Instant] = Map.empty
)

/**
 * What a project asks of its database (feature 041): replicas beside the primary, whether a write
 * waits for one of them, how long its backups are kept, and how often a restore is rehearsed. The
 * same rules on both ends: `problems` names everything wrong at once.
 */
final case class DatabaseSetting(
    replicas: Int = 0,
    synchronous: Boolean = false,
    retentionDays: Option[Int] = None,
    rehearse: Option[String] = None,
    /**
     * `own` asks for a managed database host of the project's own (feature 071), before its first
     * database; `shared`, or absent, is the installation's shared one.
     */
    host: Option[String] = None,
    /** How large a host of the project's own is, in a word the cloud provider knows. */
    hostClass: Option[String] = None,
    /**
     * Answered, never asked: `cluster` or `managed`, where the project's database was made. Absent
     * before its first one, until when a project may still say where it goes.
     */
    backend: Option[String] = None,
    /** Answered, never asked: `shared` or `own`, the managed host the project is on. */
    hostInUse: Option[String] = None
):
  /** What a member asked, without what the control plane answers beside it. */
  def asked: DatabaseSetting = copy(backend = None, hostInUse = None)

  /** This setting, on the host and of the class another one names where this one names none. */
  def onHostOf(other: DatabaseSetting): DatabaseSetting =
    val named = host.orElse(other.host)
    copy(
      host = named,
      hostClass = hostClass.orElse(other.hostClass.filter(_ => named == other.host))
    )

  def wantsOwnHost: Boolean = host.contains(DatabaseSetting.OwnHost)

  /** Every rule broken; `floorDays` is the least the installation keeps backups for. */
  def problems(floorDays: Int): Vector[String] =
    Vector(
      Option.when(replicas < 0 || replicas > DatabaseSetting.MaxReplicas)(
        s"replicas must be between 0 and ${DatabaseSetting.MaxReplicas}, not $replicas"
      ),
      Option.when(synchronous && replicas == 0)(
        "a synchronous database needs at least one replica to wait for"
      ),
      retentionDays
        .filter(_ < floorDays)
        .map(d => s"backups are kept at least $floorDays days on this installation, not $d"),
      rehearse
        .filterNot(DatabaseSetting.Schedules.contains)
        .map(s => s"a rehearsal is daily or weekly, not '$s'"),
      host
        .filterNot(DatabaseSetting.Hosts.contains)
        .map(h => s"a database host is shared or own, not '$h'"),
      Option.when(hostClass.isDefined && !wantsOwnHost)(
        "a class is asked of a database host of the project's own; the shared one's is the " +
          "installation's"
      ),
      hostClass
        .filterNot(_.matches(DatabaseSetting.Class))
        .map(_ =>
          "a class is 1 to 63 letters, digits, '.', '_' and '-', beginning with a letter or a digit"
        )
    ).flatten

object DatabaseSetting:
  val MaxReplicas: Int = 4

  /** A cloud's own words for a size, and no more than words: the setting is kept for ever. */
  val Class: String          = "[A-Za-z0-9][A-Za-z0-9._-]{0,62}"
  val Schedules: Set[String] = Set("daily", "weekly")
  val SharedHost: String     = "shared"
  val OwnHost: String        = "own"
  val Hosts: Set[String]     = Set(SharedHost, OwnHost)

/**
 * One topic past a restore's moment: the messages newer than it (`after`), and for a group, how
 * many of them it has read (`read`), with the services that publish to it or read it.
 */
final case class TopicDivergence(
    topic: String,
    group: Option[String] = None,
    after: Long = 0L,
    read: Option[Long] = None,
    services: Vector[String] = Vector.empty
)

/**
 * What one service's database holds in a restore: whether it is there at all, the rows of the
 * tables the platform keeps, the highest journal sequence, and the names of the service secrets
 * changed after the restore point — never a value.
 */
final case class ServiceVerification(
    name: String,
    present: Boolean,
    journalRows: Long = 0L,
    stateRows: Long = 0L,
    offsetRows: Long = 0L,
    timerRows: Long = 0L,
    highestSequence: Long = 0L,
    changedSecrets: Vector[String] = Vector.empty
)

/** `POST /services/{p}/{n}/switch` (feature 041): the cluster to move the service onto. */
final case class SwitchRequest(cluster: String)

/**
 * One thing done to a project, for `GET /projects/{id}/history`: to its database (feature 041), or
 * to one of its topics (feature 043), when `topic` names it. A topic's `kind` is `topic-declared`,
 * `topic-changed`, `topic-filled` (by the platform, with no one in `by`) or `topic-removed`, and
 * `changes` holds each setting it changed.
 */
final case class ProjectHistoryView(
    kind: String,
    by: Option[String] = None,
    at: Option[Instant] = None,
    detail: Option[String] = None,
    topic: Option[String] = None,
    changes: Vector[SettingChange] = Vector.empty
)

/**
 * One line of history's backups.
 *
 * @param phase
 *   `backing up`, `failing` or `not backed up`
 * @param lastRestorable
 *   now less the archive's lag: a moment the archive has not reached cannot be restored to
 * @param failing
 *   why it is failing, or not backed up, in the archiver's words where it has them
 */
final case class BackupLine(
    line: String,
    cluster: String,
    phase: String,
    lastBaseBackup: Option[Instant] = None,
    firstRestorable: Option[Instant] = None,
    lastRestorable: Option[Instant] = None,
    archiveLagSeconds: Option[Double] = None,
    failing: Option[String] = None,
    copiedAt: Option[Instant] = None
)

/** The live project database: its instances, which is primary, and what holds a write. */
final case class ProjectDatabase(
    cluster: String,
    instances: Int,
    readyInstances: Int,
    primary: Option[String] = None,
    synchronous: Boolean = false,
    writesWaitingOn: Option[String] = None,
    /** `cluster` or `managed` (feature 071); absent before the project's first database. */
    backend: Option[String] = None,
    /** `shared` or `own`: which managed database host the project is on. */
    host: Option[String] = None,
    /** The replicas asked for; `instances` says what was made, the primary included. */
    replicasAsked: Option[Int] = None,
    /** Why the project's database host is not there, in the cloud provider's words. */
    detail: Option[String] = None
):
  def isManaged: Boolean = backend.contains("managed")

/** `GET /installation`'s `database` (feature 071): where project databases are made. */
final case class InstallationDatabase(
    /** `cluster` or `managed`: for a project with no database yet. */
    backend: String,
    /** Whether an owner may ask for a database host of a project's own. */
    ownHosts: Boolean,
    /** The shared database host's class, empty for the cloud provider's smallest. */
    sharedClass: String = ""
)

/** `POST …/services/{name}/database/credential` (feature 071): the generation asked for. */
final case class ManagedCredentialReissued(project: String, service: String, generation: Int)

/** `POST /installation/database/restores` (feature 071): the moment to restore to. */
final case class SharedRestoreRequest(targetTime: Instant)

/** `POST /installation/database/switch`: a restore's name, or `shared` for the host it left. */
final case class SharedSwitchRequest(to: String)

/**
 * A restore of the shared database host, for every project on it: who asked, how far it has got
 * (`Restoring` until every project's databases are checked, `Failed` when one's could not be), and
 * what each project's services hold. `switches` is who moved the projects, when, and where.
 */
final case class SharedRestoreView(
    name: String,
    moment: Instant,
    phase: String,
    requestedBy: Option[String] = None,
    requestedAt: Option[Instant] = None,
    reachedAt: Option[Instant] = None,
    projects: Vector[SharedRestoreProject] = Vector.empty,
    switches: Vector[SharedSwitchRecord] = Vector.empty
)

final case class SharedRestoreProject(
    project: String,
    phase: String,
    services: Vector[ServiceVerification] = Vector.empty,
    detail: Option[String] = None
)

final case class SharedSwitchRecord(
    from: String,
    to: String,
    by: Option[String] = None,
    at: Option[Instant] = None
)

/** What a switch of the shared host did: the projects moved, and what was not, with why. */
final case class SharedSwitched(
    to: String,
    switched: Vector[String] = Vector.empty,
    notSwitched: Vector[NotSwitched] = Vector.empty
)

/** A project, or one service of it, a switch left where it was. */
final case class NotSwitched(project: String, service: Option[String] = None, why: String)

/**
 * The installation's backups (feature 041), `backups` on `GET /installation`: where they go and how
 * safely.
 *
 * @param sharesFailureDomain
 *   the backups are in the cluster they back up: Garage with no secondary store
 * @param encryption
 *   how a backup is encrypted at rest, or `none` and why
 * @param controlPlane
 *   the control plane's own database's backups, when it can read them
 */
final case class InstallationStatus(
    backupTarget: String,
    retentionDays: Int,
    copyRequired: Boolean,
    sharesFailureDomain: Boolean,
    encryption: String,
    controlPlane: Option[BackupLine] = None,
    notBackedUp: Option[String] = None,
    /** The copy of every bucket to a store outside the cluster, where the installation has one. */
    secondaryStore: Option[SecondaryStore] = None
)

/**
 * The last copy of the installation's buckets to its secondary store: when the last one completed
 * and when one last failed and why, how many buckets it copied, and how many objects it deleted
 * from the copy because the installation no longer held them.
 */
final case class SecondaryStore(
    lastCompleted: Option[Instant] = None,
    lastFailed: Option[Instant] = None,
    failure: Option[String] = None,
    buckets: Option[Int] = None,
    deletedObjects: Option[Long] = None
)

object BackupPhrases:

  /** The operator's word for a line's phase, as `BackupLine.phase` documents it. */
  def phase(reported: String): String = reported match
    case "BackingUp"   => "backing up"
    case "Failing"     => "failing"
    case "NotBackedUp" => "not backed up"
    case other         => other

  /** What every restore says of the broker (FR-020a). */
  val Republished: String =
    "the broker is not restored: a message published again from a restored journal is read " +
      "again by every view and consumer that reads its topic; its id is the one it carried before, " +
      "which protects only a reader that deduplicates by it"

  /** What a status says when the installation backs nothing up. */
  val NoTarget: String = "nothing is backed up: the installation has no backup target"

  /** Where a managed project's backups are, on an installation that names no target of its own. */
  val ManagedNoTarget: String =
    "the installation has no backup target: managed project databases are backed up by the cloud, " +
      "and nothing else is backed up"

  /** Why a project on the shared database host restores, switches and rehearses nothing (071). */
  val SharedHostRestore: String =
    "a platform administrator restores the shared database host; a project restores itself only " +
      "on a database host of its own"

  /** What an installation on Garage says of how its backups are encrypted (research R2). */
  val GarageEncryption: String =
    "none: Garage holds no key the archiver can send, so a backup is protected by its bucket's " +
      "credential and by the installation's volume encryption"
