package ankka.operator.cloud

import ankka.crd.{CloudKinds, CloudResourceSpec, CloudResourceStatus}
import ankka.operator.CloudRequests.Keys

import java.security.SecureRandom
import java.time.Instant
import scala.collection.mutable
import scala.concurrent.duration.{DurationInt, FiniteDuration}
import scala.util.Try

/** A login of one database, as the database itself knows it, with what the provider wrote on it. */
final case class Login(name: String, live: Boolean, note: String)

/** How far one scripted database host has got. */
enum ServerState:
  case Making(detail: String)
  case Up(ready: Int)

/**
 * The Postgres servers behind the scripted cloud provider's database hosts (feature 071, R15): none
 * at all, remembered in maps (`MadeUp`), or real ones in the suite's cluster (`PostgresInCluster`).
 * Everything here is what the cloud would do; what the contract asks is `ScriptedDatabases`.
 */
trait ScriptedServers:
  def exists(id: String): Boolean

  /** Begin a server, empty, or holding what `from` held at the mark given. */
  def make(id: String, instances: Int, synchronous: Boolean, from: Option[(String, Instant)]): Unit

  /** Change how many instances one already made runs. */
  def resize(id: String, instances: Int, synchronous: Boolean): Unit
  def state(id: String): ServerState

  /** Host and port, on the cluster's own network and nowhere else. */
  def address(id: String): (String, String)
  def authority: String
  def remove(id: String): Unit

  /**
   * Keep what a server holds now under this time: the only moments a test double can go back to.
   */
  def mark(id: String, at: Instant): Unit

  /** The latest mark of a server at or before a moment. */
  def markBefore(id: String, moment: Instant): Option[Instant]

  def databases(id: String): Set[String]

  /** Whose a role says it is; `None` when there is no such role, `""` when it does not say. */
  def ownedBy(id: String, name: String): Option[String]

  /** What no service may open on a host, though Postgres opens it to everyone. */
  def close(id: String): Unit

  /**
   * The owner, who cannot log in and says whose it is, then the database it owns, which nobody else
   * may connect to and which may hold only so many connections of the host's.
   */
  def createDatabase(id: String, name: String, owner: String): Unit

  /** Every login on a server, whatever it is a member of. */
  def everyLogin(id: String): Vector[Login]

  /** The logins that are members of an owner. */
  def logins(id: String, owner: String): Vector[Login]

  /** A login that acts as the owner from the moment it connects. */
  def createLogin(id: String, owner: String, login: String, password: String, note: String): Unit

  /** A login that may read every database given and write nothing. */
  def createReader(id: String, login: String, password: String, databases: Vector[String]): Unit
  def note(id: String, login: String, note: String): Unit

  /** The login logs in no more and its sessions are over; it is not removed. */
  def end(id: String, login: String): Unit

object ScriptedServers:

  /** Servers that are nowhere: for a suite with no cluster, which asks only what was answered. */
  final class MadeUp extends ScriptedServers:
    private final case class Server(
        var instances: Int,
        databases: mutable.Set[String] = mutable.Set.empty,
        logins: mutable.LinkedHashMap[String, (String, Boolean, String)] =
          mutable.LinkedHashMap.empty,
        owners: mutable.Map[String, String] = mutable.Map.empty
    )
    private val servers = mutable.Map.empty[String, Server]
    private val marks   = mutable.Map.empty[String, Vector[(Instant, Server)]]

    /** Every password issued, so a test can ask whether a login would be let in. */
    val passwords: mutable.Map[(String, String), String] = mutable.Map.empty

    def exists(id: String): Boolean = servers.contains(id)
    def make(id: String, instances: Int, sync: Boolean, from: Option[(String, Instant)]): Unit =
      val held = from.flatMap((s, at) => marks.getOrElse(s, Vector.empty).findLast(_._1 == at))
      servers(id) = held match
        case Some((_, was)) =>
          Server(instances, was.databases.clone(), was.logins.clone(), was.owners.clone())
        case None => Server(instances)
    def resize(id: String, instances: Int, sync: Boolean): Unit =
      servers(id).instances = instances
    def state(id: String): ServerState        = ServerState.Up(servers(id).instances)
    def address(id: String): (String, String) = s"$id.scripted.invalid" -> "5432"
    val authority: String                     = "-----BEGIN CERTIFICATE-----\nscripted\n"
    def remove(id: String): Unit              = servers.remove(id): Unit
    def mark(id: String, at: Instant): Unit   =
      val now = servers(id)
      marks(id) = marks.getOrElse(id, Vector.empty) :+
        (at -> Server(
          now.instances,
          now.databases.clone(),
          now.logins.clone(),
          now.owners.clone()
        ))
    def markBefore(id: String, moment: Instant): Option[Instant] =
      marks.getOrElse(id, Vector.empty).map(_._1).filterNot(_.isAfter(moment)).lastOption
    def databases(id: String): Set[String]                = servers(id).databases.toSet
    def ownedBy(id: String, name: String): Option[String] = servers(id).owners.get(name)
    def close(id: String): Unit                           = ()

    /** A role that was there before anyone asked: the cloud's, or the provider's own. */
    def foreign(id: String, name: String): Unit = servers(id).owners(name) = ""

    /** A database somebody made by hand, under a role of another name. */
    def stray(id: String, name: String): Unit = servers(id).databases += name: Unit
    def createDatabase(id: String, name: String, owner: String): Unit =
      servers(id).owners(name) = owner
      servers(id).databases += name: Unit
    def everyLogin(id: String): Vector[Login] =
      servers(id).logins.toVector.map { case (name, (_, live, note)) => Login(name, live, note) }
    def logins(id: String, owner: String): Vector[Login] =
      servers(id).logins.toVector.collect { case (name, (`owner`, live, note)) =>
        Login(name, live, note)
      }
    def createLogin(id: String, owner: String, login: String, password: String, n: String): Unit =
      servers(id).logins(login) = (owner, true, n)
      passwords(id -> login) = password
    def createReader(id: String, login: String, password: String, dbs: Vector[String]): Unit =
      servers(id).logins(login) = ("", true, "reader")
      passwords(id -> login) = password
    def note(id: String, login: String, n: String): Unit =
      servers(id).logins.updateWith(login)(_.map((o, l, _) => (o, l, n))): Unit
    def end(id: String, login: String): Unit =
      servers(id).logins.updateWith(login)(_.map((o, _, n) => (o, false, n))): Unit

    /** Whether a login would be let in: for the assertions of a suite with no Postgres. */
    def admits(id: String, login: String): Boolean =
      servers.get(id).flatMap(_.logins.get(login)).exists(_._2)

/**
 * The cloud account the scripted cloud provider pretends to make database hosts in, which outlives
 * any one run of the provider: what was made, for whom and where, and what the cloud would say of
 * its backups. A provider that restarts finds its hosts here, as one finds them in an account.
 */
final class ScriptedDatabaseAccount(val servers: ScriptedServers = ScriptedServers.MadeUp()):
  private[cloud] final case class Host(
      account: String,
      location: String,
      /** What a host was made with and cannot be changed: its class, purpose and origin. */
      fixed: Map[String, String],
      madeAt: Instant,
      reached: Option[Instant]
  ):
    def purpose: String = fixed(Keys.Purpose)
  private[cloud] val hosts = mutable.Map.empty[String, Host]
  private val removals     = mutable.Map.empty[String, Int].withDefaultValue(0)

  private[cloud] def removed(purpose: String): Unit = removals(purpose) += 1

  /** How many hosts of each purpose were ever removed: every purpose but one must stay at none. */
  def removalsByPurpose: Map[String, Int] = removals.toMap

  def ids: Set[String] = hosts.keySet.toSet

  /** Takes every host away and forgets it, counting none: a suite's own cleaning up. */
  def forget(): Unit =
    hosts.keySet.toVector.foreach(servers.remove)
    hosts.clear()

/**
 * The three database kinds of the contract as the scripted cloud provider fulfils them (feature
 * 071, `contracts/provider.md`): the arrangement of logins the provider's page recommends, backup
 * facts from a script, and the one removal.
 */
final class ScriptedDatabases(
    account: String,
    grace: FiniteDuration,
    clock: () => Instant,
    val cloud: ScriptedDatabaseAccount = ScriptedDatabaseAccount(),
    /** The classes this provider knows; the empty one is its smallest. */
    classes: Set[String] = Set("", "small", "large"),
    /** How many standbys this cloud runs, however many are asked: most give one. */
    mostReplicas: Int = 1,
    /** How often a host's outputs are written again with nothing changed. */
    reportEvery: FiniteDuration = 5.minutes
):
  import ScriptedDatabases.*

  private val servers = cloud.servers
  private val failing = mutable.Map.empty[String, String]
  private val silent  = mutable.Set.empty[String]
  private val random  = SecureRandom()
  private var stopAt  = Option.empty[Step]
  private val issues  = mutable.ArrayBuffer.empty[Issued]
  private val endings = mutable.ArrayBuffer.empty[Ended]

  def issued: Vector[Issued] = synchronized(issues.toVector)
  def ended: Vector[Ended]   = synchronized(endings.toVector)

  // ── the script ────────────────────────────────────────────────────────────

  /** The cloud says this host's backups are failing, and why; `None` says they work again. */
  def backupsFailing(requestName: String, why: Option[String]): Unit = synchronized {
    why.fold(failing.remove(hostId(requestName)): Unit)(w => failing(hostId(requestName)) = w)
  }

  /**
   * Stop, or start again, writing this host's outputs: a provider that is there and not looking.
   */
  def silence(requestName: String, quiet: Boolean): Unit = synchronized {
    if quiet then silent += requestName: Unit else silent -= requestName: Unit
  }

  /** The provider dies once, the next time it reaches this step of a credential's making. */
  def stopOnceAfter(step: Step): Unit = synchronized { stopAt = Some(step) }

  private def reached(step: Step): Unit =
    if stopAt.contains(step) then
      stopAt = None
      throw ProviderStopped(step)

  // ── a database host ───────────────────────────────────────────────────────

  def host(
      name: String,
      spec: CloudResourceSpec,
      base: CloudResourceStatus,
      previous: Option[CloudResourceStatus]
  ): CloudResourceStatus = synchronized {
    val p       = spec.parameters
    val now     = clock()
    val id      = hostId(name)
    val purpose = p.getOrElse(Keys.Purpose, "")
    // A host that is there goes on being where it was, whatever is refused of it.
    val told                   = previous.fold(Map.empty[String, String])(_.outputs)
    def failed(reason: String) =
      base.copy(phase = CloudKinds.Failed, detail = Some(reason), outputs = told)
    val asksRemoval = p.get(Keys.Remove).contains("true") || p.contains(Keys.ExpiresAt)
    val expired     = instant(p.get(Keys.ExpiresAt)).exists(!_.isAfter(now))
    val fixed       =
      p.view.filterKeys(FixedOnceMade).toMap.withDefaultValue("") ++ Map(Keys.Purpose -> purpose)
    cloud.hosts.get(id) match
      case _ if asksRemoval && purpose != "rehearsal" => failed(RemovesOnlyRehearsals)
      case Some(made) if p.get(Keys.Remove).contains("true") || expired =>
        servers.remove(id)
        cloud.hosts.remove(id)
        cloud.removed(made.purpose)
        base.copy(phase = CloudKinds.Removed)
      case None if p.get(Keys.Remove).contains("true") || expired =>
        base.copy(phase = CloudKinds.Removed)
      case _ if !classes(p.getOrElse(Keys.Class, "")) =>
        failed(
          s"the class '${p(Keys.Class)}' is not one of this provider's: " +
            classes.filter(_.nonEmpty).toVector.sorted.mkString(", ")
        )
      case Some(made) if made.account != account || made.location != base.location =>
        failed("made in another account or location")
      case Some(made) if made.fixed != fixed =>
        failed("a database host's class, purpose and origin are fixed once it is made")
      case Some(made) =>
        val (instances, sync) = asked(p)
        if previous.exists(_.phase != CloudKinds.Waiting) &&
          previous.flatMap(_.observedGeneration) != base.observedGeneration
        then servers.resize(id, instances, sync)
        report(id, made, p, base, previous, now)
      case None =>
        origin(p, now).flatMap { from =>
          val (instances, sync) = asked(p)
          servers.make(id, instances, sync, from)
          val made = cloud.Host(account, base.location, fixed, now, from.map(_._2))
          cloud.hosts(id) = made
          Right(report(id, made, p, base, previous, now))
        } match
          case Right(status) => status
          case Left(reason)  => failed(reason)
  }

  private def asked(p: Map[String, String]): (Int, Boolean) =
    val replicas = p.get(Keys.Replicas).flatMap(_.toIntOption).getOrElse(0).min(mostReplicas)
    (1 + replicas, p.get(Keys.Synchronous).contains("true") && replicas > 0)

  /** What a restore or a rehearsal is made from, or why it cannot be. */
  private def origin(
      p: Map[String, String],
      now: Instant
  ): Either[String, Option[(String, Instant)]] =
    p.get(Keys.FromHost).filter(_.nonEmpty) match
      case None                                      => Right(None)
      case Some(from) if !cloud.hosts.contains(from) =>
        Left(s"no database host '$from' was made here")
      case Some(from) =>
        val first = cloud.hosts(from).madeAt
        instant(p.get(Keys.Moment)) match
          case Some(moment) if !moment.isBefore(first) && !moment.isAfter(now) =>
            servers
              .markBefore(from, moment)
              .map(at => Some(from -> at))
              .toRight(s"nothing was marked on '$from' at or before $moment")
          case _ =>
            Left(s"${p.getOrElse(Keys.Moment, "no moment")} cannot be reached: $first to $now can")

  private def report(
      id: String,
      made: cloud.Host,
      p: Map[String, String],
      base: CloudResourceStatus,
      previous: Option[CloudResourceStatus],
      now: Instant
  ): CloudResourceStatus =
    servers.state(id) match
      case ServerState.Making(detail) =>
        base.copy(
          phase = CloudKinds.Waiting,
          detail = Some(detail),
          outputs = previous.fold(Map.empty[String, String])(_.outputs)
        )
      case ServerState.Up(ready) =>
        // Before anyone is told where it is, not when a database is first asked for on it: a restore
        // that fails its check, and every rehearsal, is never asked for one.
        if !previous.exists(s => Set(CloudKinds.Ready, CloudKinds.Recovered)(s.phase)) then
          servers.close(id)
          endCarried(id, made, servers.everyLogin(id))
        val (instances, sync) = asked(p)
        val (address, port)   = servers.address(id)
        val recovered         = previous.fold(made.madeAt.isBefore(now))(_.recovered)
        val broken            = failing.get(id)
        base.copy(
          phase = if recovered then CloudKinds.Recovered else CloudKinds.Ready,
          recovered = recovered,
          outputs = Map(
            Keys.HostId            -> id,
            Keys.Host              -> address,
            Keys.Port              -> port,
            Keys.Authority         -> servers.authority,
            Keys.ServerName        -> "",
            Keys.Verification      -> "verify-full",
            Keys.EncryptedWith     -> p.getOrElse(Keys.KmsKey, ""),
            Keys.Instances         -> instances.toString,
            Keys.ReadyInstances    -> ready.toString,
            Keys.Synchronous       -> sync.toString,
            Keys.Backups           -> (if broken.isEmpty then "on" else "failing"),
            Keys.LastBaseBackup    -> made.madeAt.toString,
            Keys.FirstRestorable   -> made.madeAt.toString,
            Keys.LastRestorable    -> now.toString,
            Keys.ArchiveLagSeconds -> "5",
            Keys.ReportedAt        -> now.toString
          ) ++ broken.map(Keys.BackupDetail -> _) ++
            made.reached.map(Keys.ReachedMoment -> _.toString)
        )

  /** Whether a host already answered is to be answered again: it is being made, or is due. */
  def again(name: String, spec: CloudResourceSpec, previous: CloudResourceStatus): Boolean =
    synchronized {
      val now = clock()
      spec.kind == CloudKinds.DatabaseHost && !silent(name) && {
        previous.phase match
          case CloudKinds.Waiting                      => true
          case CloudKinds.Ready | CloudKinds.Recovered =>
            instant(spec.parameters.get(Keys.ExpiresAt)).exists(!_.isAfter(now)) ||
            instant(previous.outputs.get(Keys.ReportedAt))
              .forall(at => !now.isBefore(at.plusMillis(reportEvery.toMillis)))
          case _ => false
      }
    }

  // ── a database ────────────────────────────────────────────────────────────

  def database(
      spec: CloudResourceSpec,
      base: CloudResourceStatus,
      previous: Option[CloudResourceStatus]
  ): CloudResourceStatus = synchronized {
    val id   = spec.parameters(Keys.Host)
    val name = spec.parameters(Keys.Name)
    cloud.hosts.get(id) match
      case None       => base.copy(phase = CloudKinds.Failed, detail = Some(unknownHost(id)))
      case Some(made) =>
        // What is already there under the name is this service's only if it says so: a role of the
        // cloud's or the provider's own is never adopted, whatever a project calls itself.
        val mine   = s"${spec.subject.project}/${spec.subject.service}"
        val holder = servers.ownedBy(id, name)
        if holder.exists(_ != mine) ||
          holder.isEmpty && servers.databases(id).contains(name)
        then
          return base.copy(
            phase = CloudKinds.Failed,
            detail = Some(s"'$name' is already on the host and is not this service's")
          )
        val before = servers.databases(id).contains(name)
        if !before then servers.createDatabase(id, name, mine)
        // Again, and of this service's alone: the others' checks may still be reading the copy.
        endCarried(id, made, servers.logins(id, name))
        val recovered = previous.map(_.recovered).getOrElse(before)
        base.copy(
          phase = if recovered then CloudKinds.Recovered else CloudKinds.Ready,
          recovered = recovered,
          outputs = Map(Keys.Database -> name, Keys.Owner -> name)
        )
  }

  /**
   * A copy holds the logins of the moment it is of, the ended ones live again. Told apart by the
   * host they were made on, which is on each: one made here since is a service's now.
   */
  private def endCarried(id: String, made: cloud.Host, of: Vector[Login]): Unit =
    if made.purpose == "restore" || made.purpose == "rehearsal" then
      of.filter(l => l.live && !l.note.startsWith(s"$id ")).foreach { l =>
        servers.end(id, l.name)
        endings += Ended(l.name, 0L, clock(), "carried")
      }

  // ── a login ───────────────────────────────────────────────────────────────

  def credential(
      namespace: String,
      spec: CloudResourceSpec,
      base: CloudResourceStatus,
      previous: Option[CloudResourceStatus],
      secrets: SecretWrites
  ): CloudResourceStatus = synchronized {
    val p          = spec.parameters
    val id         = p(Keys.Host)
    val secretName = p(Keys.SecretName)
    cloud.hosts.get(id) match
      case None => base.copy(phase = CloudKinds.Failed, detail = Some(unknownHost(id)))
      case Some(made) if p(Keys.Access) == Keys.Read =>
        if made.purpose != "restore" && made.purpose != "rehearsal" then
          base.copy(
            phase = CloudKinds.Failed,
            detail = Some("a read login is made only on a restore or a rehearsal")
          )
        else if previous.exists(_.phase == CloudKinds.Ready) then
          previous.get.copy(observedGeneration = base.observedGeneration)
        else
          val login    = readerName(spec.subject.project, id)
          val password = secret()
          servers.createReader(id, login, password, p(Keys.Database).split(',').toVector)
          secrets.create(namespace, secretName, entries(login, password)) match
            case SecretWrites.Outcome.Created => ()
            // Written by an attempt that never reported: this login's password is the newer one.
            case SecretWrites.Outcome.Exists =>
              secrets.patch(namespace, secretName, entries(login, password))
          ready(base, secretName, 1L, clock())
      case Some(_) =>
        own(namespace, id, p(Keys.Database), secretName, spec, base, previous, secrets)
  }

  // model:start credential.provider
  private def own(
      namespace: String,
      id: String,
      owner: String,
      secretName: String,
      spec: CloudResourceSpec,
      base: CloudResourceStatus,
      previous: Option[CloudResourceStatus],
      secrets: SecretWrites
  ): CloudResourceStatus =
    val wanted  = math.max(spec.credentialGeneration, 1L)
    val inPlace = previous.flatMap(_.credentialGeneration)
    if inPlace.exists(_ >= wanted) then
      previous.get.copy(observedGeneration = base.observedGeneration)
    else
      val before   = servers.logins(id, owner)
      val login    = nextName(owner, wanted, before.map(_.name).toSet)
      val password = secret()
      servers.createLogin(id, owner, login, password, s"$id made")
      issues += Issued(secretName, wanted, clock())
      reached(Step.Made)
      val written = inPlace match
        case Some(_) =>
          secrets.patch(namespace, secretName, entries(login, password))
          true
        case None =>
          secrets.create(namespace, secretName, entries(login, password)) ==
            SecretWrites.Outcome.Created
      if written then
        reached(Step.Written)
        before.filter(_.live).foreach(l => replaced(id, l, wanted, previous))
        servers.note(id, login, s"$id written $wanted")
      else
        // Which of them the Secret holds, nothing here can say: so none is ended but this one.
        before
          .filter(l => l.live && !l.note.startsWith(s"$id until "))
          .foreach(l => servers.note(id, l.name, s"$id made"))
        servers.end(id, login)
        endings += Ended(secretName, wanted, clock(), "conflict")
      reached(Step.Marked)
      ready(base, secretName, wanted, clock())

  /**
   * What a login not in the Secret says of itself: which generation replaced it, and once that
   * one's report is known, when it ends. Written before another report takes the place of that one,
   * so issuing again puts nothing off. One whose replacement was never reported is not timed: its
   * instances have not been told of another.
   */
  private def replaced(
      id: String,
      login: Login,
      wanted: Long,
      previous: Option[CloudResourceStatus]
  ): Unit =
    val by       = login.note.stripPrefix(s"$id replaced ").toLongOption
    val reported = previous.flatMap(_.credentialGeneration).getOrElse(0L)
    if !login.note.startsWith(s"$id until ") then
      servers.note(
        id,
        login.name,
        by.filter(_ <= reported)
          .flatMap(_ => instant(previous.flatMap(_.credentialReportedAt)))
          .fold(s"$id replaced ${by.getOrElse(wanted)}")(at =>
            s"$id until ${at.plusMillis(grace.toMillis)}"
          )
      )
  // model:end credential.provider

  /**
   * End what a request already answered has outlived: the logins a raised generation replaced, once
   * the grace has passed since the report, and a reader past its time. From the request, its status
   * and the database, so a provider that restarted does the same.
   */
  def tend(spec: CloudResourceSpec, status: CloudResourceStatus): Unit = synchronized {
    val p   = spec.parameters
    val id  = p(Keys.Host)
    val now = clock()
    if cloud.hosts.contains(id) then
      if p(Keys.Access) == Keys.Read then
        if instant(p.get(Keys.ExpiresAt)).exists(!_.isAfter(now)) then
          servers.end(id, readerName(spec.subject.project, id))
      else sweep(id, p(Keys.Database), p(Keys.SecretName), spec, status, now)
  }

  // model:start credential.sweep
  private def sweep(
      id: String,
      owner: String,
      secretName: String,
      spec: CloudResourceSpec,
      status: CloudResourceStatus,
      now: Instant
  ): Unit =
    // Its own time first, with whatever has been asked and reported since.
    for
      l  <- servers.logins(id, owner) if l.live && l.note.startsWith(s"$id until ")
      at <- instant(Some(l.note.stripPrefix(s"$id until "))) if !now.isBefore(at)
    do
      servers.end(id, l.name)
      endings += Ended(secretName, 0L, now, "rotated")
    val reported = status.credentialGeneration
    val passed   =
      instant(status.credentialReportedAt).exists(at =>
        !now.isBefore(at.plusMillis(grace.toMillis))
      )
    if passed && reported.contains(math.max(spec.credentialGeneration, 1L)) then
      val all  = servers.logins(id, owner)
      val held = all.find(l => reported.exists(g => l.note == s"$id written $g"))
      held.foreach { inPlace =>
        all.filter(l => l.live && l.name != inPlace.name).foreach { l =>
          servers.end(id, l.name)
          endings += Ended(secretName, reported.get - 1, now, "rotated")
        }
      }
  // model:end credential.sweep

  private def ready(
      base: CloudResourceStatus,
      secretName: String,
      generation: Long,
      at: Instant
  ): CloudResourceStatus =
    base.copy(
      phase = CloudKinds.Ready,
      outputs = Map(Keys.SecretName -> secretName),
      credentialGeneration = Some(generation),
      credentialReportedAt = Some(at.toString)
    )

  private def secret(): String =
    val bytes = new Array[Byte](24)
    random.nextBytes(bytes)
    java.util.HexFormat.of().formatHex(bytes)

object ScriptedDatabases:

  /** The steps of making a login a provider can stop between, as the model has them. */
  enum Step:
    case Made, Written, Marked

  /** The scripted provider stopped, as a process does: its answer is never written. */
  final case class ProviderStopped(after: Step) extends RuntimeException(s"stopped after $after")

  val RemovesOnlyRehearsals: String = "only a database host made for a rehearsal is removed"

  /** What a login's Secret holds: what the runtime reads, and nothing else. */
  def entries(login: String, password: String): Map[String, String] =
    Map("ANKKA_DB_USER" -> login, "ANKKA_DB_PASSWORD" -> password)

  /** What the provider knows a host as: from its request's name, so a restart finds it. */
  def hostId(requestName: String): String = requestName.replace('.', '-')

  /**
   * One a project on each host: a restore of the shared host is checked for every project on it,
   * each with a login of its own, and one name for them all would give the second the first one's.
   */
  def readerName(projectId: String, hostId: String): String =
    val of = java.util.HexFormat
      .of()
      .formatHex(
        java.security.MessageDigest.getInstance("SHA-256").digest(s"$projectId/$hostId".getBytes)
      )
    s"verify_${projectId.replace('-', '_').take(40)}_${of.take(12)}"

  /**
   * A login no attempt has used: `<owner>_g<n>`, then `<owner>_g<n>_2`. Never one that is there,
   * since making it again would change the password the Secret may already hold (the model's
   * `namedByGeneration`).
   */
  def nextName(owner: String, generation: Long, taken: Set[String]): String =
    val first = s"${owner}_g$generation"
    (first +: LazyList.from(2).map(n => s"${first}_$n")).find(!taken(_)).get

  private val FixedOnceMade: Set[String] =
    Set(Keys.Class, Keys.Purpose, Keys.FromHost, Keys.Moment)

  private def unknownHost(id: String): String = s"no database host '$id' was made here"

  private def instant(text: Option[String]): Option[Instant] =
    text.filter(_.nonEmpty).flatMap(t => Try(Instant.parse(t)).toOption)
