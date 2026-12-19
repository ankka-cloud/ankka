package ankka.operator

import ankka.crd.{
  AnkkaProject,
  AnkkaProjectStatus,
  AnkkaService,
  CloudResource,
  Databases,
  Recovery,
  RehearsalEntry,
  RehearsalStatus,
  RestoreEntry,
  RestoreStatus,
  ServiceVerification
}
import ankka.operator.CloudRequests.{DatabaseAccess, HostPurpose, Keys, Requester}
import io.fabric8.kubernetes.api.model.batch.v1.{Job, JobBuilder, JobSpecBuilder}
import io.fabric8.kubernetes.api.model.{
  ContainerBuilder,
  EnvFromSourceBuilder,
  EnvVarBuilder,
  ObjectMetaBuilder,
  PodSpecBuilder,
  PodTemplateSpecBuilder,
  SecretEnvSourceBuilder
}

import java.time.{Duration, Instant}
import scala.jdk.CollectionConverters.*
import scala.util.Try

/** How far a Job of the operator's has got, with what its container left behind. */
enum JobState:
  case Absent, Running
  case Succeeded(message: String)
  case Failed(message: String)

/**
 * Restores and rehearsals of a managed project database (feature 071, research R10, R12, R20): a
 * host asked for beside another, at a moment; a login that can only read; and a Job that counts
 * what each service's database holds, because there is no pod of the database's to look in. In the
 * words and the statuses of feature 041, whose commands ask for them.
 */
object ManagedRecovery:

  /**
   * What one pass does about a project's restores or rehearsals, and what is to be looked at again.
   */
  final case class Outcome[A](actions: Vector[Action], statuses: List[A], inProgress: Boolean)

  /** One project's pass, read once: what every restore and rehearsal of it is decided from. */
  final case class World(
      project: AnkkaProject,
      settings: Settings,
      cloud: CloudSettings,
      /** The project is on a host of its own. */
      own: Boolean,
      services: Vector[AnkkaService],
      observe: (String, String) => Option[CloudObservation],
      job: (String, String) => JobState,
      now: Instant
  ):
    val spec              = project.getSpec
    val projectId: String = spec.projectId
    val namespace: String = project.getMetadata.getNamespace

    /** Each service with a database of the platform's, and that database's name on every host. */
    val databases: Vector[(AnkkaService, String)] = services
      .filter(s => ManagedDatabases.provisions(s.getSpec))
      .sortBy(_.getSpec.serviceName)
      .map(s => s -> Databases.name(projectId, s.getSpec.serviceName))

    def decide(request: CloudResource): CloudPlan =
      CloudProvisioning.decide(
        request,
        observe(request.getMetadata.getNamespace, request.getMetadata.getName),
        now,
        cloud.acknowledgementBound
      )

    /** Where a restore's host is asked for. */
    def restoreAt(entry: RestoreEntry): (String, String) =
      ManagedDatabases.hostRequestAt(!entry.shared, namespace, projectId, entry.name)

    /** What the provider knows a line's host as, once it has made one. */
    def hostOf(line: String, shared: Boolean): Option[String] =
      ManagedBackups
        .facts(observe.tupled(ManagedDatabases.hostRequestAt(!shared, namespace, projectId, line)))
        .flatMap(_.get(Keys.HostId))

  /**
   * A host made from another is of its class and where it is, whatever has been asked for since: a
   * cloud makes one from another's backups, and a project's data does not change location by being
   * restored.
   */
  private def like(world: World, shared: Boolean, request: CloudResource): CloudResource =
    ManagedDatabases.keeping(
      request,
      world.observe.tupled(
        ManagedDatabases.hostRequestAt(!shared, world.namespace, world.projectId, Databases.Line)
      )
    )

  /** A provider's silence in the words a service's wait has. */
  private def said(detail: Option[String], cloud: CloudSettings): Option[String] =
    detail.map(d =>
      if d == CloudProvisioning.unanswered(cloud.provider) then
        ManagedDatabases.unanswered(cloud.provider)
      else d
    )

  // ── Restores ──────────────────────────────────────────────────────────────

  val OnTheSharedHost: String =
    "a project on the shared database host is restored with it, by a platform administrator"

  def restores(world: World, current: Option[AnkkaProjectStatus]): Outcome[RestoreStatus] =
    val previous = current.toList.flatMap(_.restores).map(r => r.name -> r).toMap
    val onLine   = world.services.flatMap(_.getSpec.databaseCluster).toSet
    val each     = world.spec.restores.toVector.map(entry =>
      restore(world, entry, previous.get(entry.name), inUse = onLine(entry.name))
    )
    Outcome(
      each.flatMap(_._1),
      each.map(_._2).toList,
      inProgress = each.exists(_._2.phase == "Restoring")
    )

  private def restore(
      world: World,
      entry: RestoreEntry,
      before: Option[RestoreStatus],
      inUse: Boolean
  ): (Vector[Action], RestoreStatus) =
    def status(phase: String, detail: Option[String] = None) =
      RestoreStatus(entry.name, entry.line, entry.targetTime, phase, detail = detail)
    before.map(_.phase) match
      case Some("Failed")             => Vector.empty -> before.get
      case Some("Verified" | "InUse") =>
        val kept = before.get.copy(phase = if inUse then "InUse" else "Verified")
        // In use it is a database host as any other: what is asked of the project's, or of the
        // shared one, is asked of it from now on, and it is made from what it was made from.
        val host = world
          .observe(world.restoreAt(entry)._1, world.restoreAt(entry)._2)
          .flatMap(_.spec)
          .flatMap(_.parameters.get(Keys.FromHost))
          .filter(_ => inUse)
          .map(from => Action.EnsureCloudResource(restoreHost(world, entry, from)))
        host.toVector ++ databasesOn(world, entry, kept) -> kept
      // A project's own restore of a host that is not its own would bring every other project's
      // data with it: the control plane refuses to write one, and nothing is asked for here.
      case _ if entry.shared == world.own => Vector.empty -> status("Failed", Some(OnTheSharedHost))
      case _                              =>
        world.hostOf(entry.line, entry.shared) match
          case None =>
            Vector.empty -> status(
              "Restoring",
              Some(s"waiting for the database host of ${entry.line}")
            )
          case Some(from) =>
            val request = restoreHost(world, entry, from)
            val ask     = Action.EnsureCloudResource(request)
            world.decide(request) match
              case CloudPlan.Waiting(detail) =>
                Vector(ask) -> status("Restoring", said(detail, world.cloud))
              case CloudPlan.Failed(why) => Vector(ask) -> status("Failed", Some(why))
              case CloudPlan.Removed     =>
                Vector(ask) -> status("Failed", Some("its host was removed"))
              case CloudPlan.Ready(outputs, _, _, _) =>
                val (actions, checked) = verify(
                  world,
                  entry.name,
                  entry.targetTime,
                  world.namespace,
                  Some(Requester.of(world.project)),
                  outputs
                )
                checked match
                  case Verification.Waiting(why) =>
                    (ask +: actions) -> status("Restoring", Some(why))
                  case Verification.Failed(why) =>
                    (ask +: actions) -> status("Failed", Some(why))
                  case Verification.Done(services) =>
                    val verified = status("Verified").copy(
                      reachedAt = outputs.get(Keys.ReachedMoment).filter(_.nonEmpty),
                      services = services
                    )
                    (ask +: actions) ++ databasesOn(world, entry, verified) -> verified

  /** The restore's host: the project's own, or the installation's, asked in one project's pass. */
  private def restoreHost(world: World, entry: RestoreEntry, from: String): CloudResource =
    val purpose = HostPurpose.Restore(from, entry.targetTime)
    like(
      world,
      entry.shared,
      if !entry.shared then
        ManagedDatabases.ownHostFor(world.project, world.settings, world.cloud, entry.name, purpose)
      else ManagedDatabases.sharedHostFor(world.settings, world.cloud, entry.name, purpose)
    )

  /**
   * A checked restore's databases, each asked for as a service's is: the provider ends the logins
   * the copy carried, and a switch then finds the database ready and needs only a login of its own.
   * A service the moment had no database of is asked for nothing there.
   */
  private def databasesOn(
      world: World,
      entry: RestoreEntry,
      checked: RestoreStatus
  ): Vector[Action] =
    val present = checked.services.filter(_.present).map(_.name).toSet
    for
      host            <- world.hostOf(entry.name, entry.shared).toVector
      (service, name) <- world.databases
      if present(service.getSpec.serviceName)
    yield Action.EnsureCloudResource(
      CloudRequests.database(world.cloud, Requester.of(service), entry.name, host, name)
    )

  // ── What a host holds ─────────────────────────────────────────────────────

  enum Verification:
    case Waiting(why: String)
    case Failed(why: String)
    case Done(services: List[ServiceVerification])

  /** How long the login a restore is checked with is asked to last. */
  val LoginLasts: Duration = Duration.ofHours(1)

  /**
   * Checks a host that is ready: a login that may read every service's database and write nothing,
   * then a Job that counts. `by` is the project, or none in a rehearsal's namespace, where its
   * resource is not and so can own nothing.
   */
  private def verify(
      world: World,
      line: String,
      moment: String,
      namespace: String,
      by: Option[Requester],
      outputs: Map[String, String]
  ): (Vector[Action], Verification) =
    ManagedHost.of(outputs) match
      case Left(why)   => Vector.empty -> Verification.Failed(why)
      case Right(host) =>
        val requester = by.getOrElse(
          Requester.of(world.project).copy(namespace = namespace, owner = None)
        )
        val name = requester.name(Databases.verifyRequest(line))
        // Said once, when the login is first asked for: a later pass must not put it off.
        val expiresAt = world
          .observe(namespace, name)
          .flatMap(_.spec)
          .flatMap(_.parameters.get(Keys.ExpiresAt))
          .getOrElse(world.now.plus(LoginLasts).toString)
        val login = CloudRequests.databaseCredential(
          world.cloud,
          requester,
          line,
          host.hostId,
          world.databases.map(_._2),
          DatabaseAccess.Read(expiresAt),
          Databases.verifySecret(line)
        )
        val asked = Vector(
          Action.EnsureDatabaseAuthority(
            ManagedDatabases.authorityConfigMap(namespace, world.projectId, line, host)
          ),
          Action.EnsureCloudResource(login)
        )
        if world.databases.isEmpty then Vector.empty -> Verification.Done(Nil)
        else
          world.decide(login) match
            case CloudPlan.Failed(why)     => asked -> Verification.Failed(why)
            case CloudPlan.Removed         => asked -> Verification.Failed("its login was removed")
            case CloudPlan.Waiting(detail) =>
              asked -> Verification.Waiting(
                said(detail, world.cloud).getOrElse(
                  "ready, and waiting for a login to read it with"
                )
              )
            case _: CloudPlan.Ready =>
              val job = verifyJob(world, line, moment, namespace, by, host)
              (asked :+ Action.EnsureVerifyJob(job)) ->
                (world.job(namespace, Databases.verifyJob(line)) match
                  case JobState.Absent | JobState.Running =>
                    Verification.Waiting("ready, and being read")
                  case JobState.Failed(message) =>
                    Verification.Failed(
                      s"it could not be read: ${
                          if message.isEmpty then "no reason was left" else message
                        }"
                    )
                  case JobState.Succeeded(message) =>
                    DatabaseQueries.Report.parse(message) match
                      case None => Verification.Failed("what it holds could not be read back")
                      case Some(report) =>
                        Verification.Done(world.databases.toList.map { (service, database) =>
                          val named = service.getSpec.serviceName
                          report.get(database) match
                            case None      => ServiceVerification(name = named, present = false)
                            case Some(row) => DatabaseQueries.parseVerification(named, row)
                        }))

  /**
   * The Job that reads a restored host: the image and the trust the schema step has, the login that
   * only reads, and the statements of `DatabaseQueries`. Its report is its container's termination
   * message, which the operator reads from the pod as it reads any pod; it ends itself.
   */
  def verifyJob(
      world: World,
      line: String,
      moment: String,
      namespace: String,
      owner: Option[Requester],
      host: ManagedHost
  ): Job =
    val labels = Map(
      Labels.ManagedByKey -> Labels.ManagedByAnkka,
      Labels.ProjectKey   -> world.projectId
    ).asJava
    def literal(name: String, value: String) =
      new EnvVarBuilder().withName(name).withValue(value).build()
    val container = new ContainerBuilder()
      .withName("verify")
      .withImage(SchemaInit.Image)
      .withImagePullPolicy("IfNotPresent")
      .withCommand("sh", "-c", DatabaseQueries.Report.script(Instant.parse(moment)))
      .withEnvFrom(
        new EnvFromSourceBuilder()
          .withSecretRef(
            new SecretEnvSourceBuilder().withName(Databases.verifySecret(line)).build()
          )
          .build()
      )
      .withEnv(
        Vector(
          literal("PGHOST", host.host),
          literal("PGPORT", host.port),
          literal("PGSSLMODE", host.verification),
          literal("PGSSLROOTCERT", s"${ZeroTrust.DatabaseCaMount}/ca.crt"),
          literal("PGCONNECT_TIMEOUT", "10"),
          literal("DATABASES", world.databases.map(_._2).mkString(" "))
        )*
      )
      .withVolumeMounts(ManagedDatabases.authorityMount)
      .withTerminationMessagePolicy("FallbackToLogsOnError")
      .build()
    new JobBuilder()
      .withMetadata(
        new ObjectMetaBuilder()
          .withNamespace(namespace)
          .withName(Databases.verifyJob(line))
          .withLabels(labels)
          .withOwnerReferences(owner.flatMap(_.owner).toList.asJava)
          .build()
      )
      .withSpec(
        new JobSpecBuilder()
          .withBackoffLimit(3)
          .withActiveDeadlineSeconds(900L)
          // Long enough for a pass to read what it left, and then nothing of it stays.
          .withTtlSecondsAfterFinished(3600)
          .withTemplate(
            new PodTemplateSpecBuilder()
              .withMetadata(new ObjectMetaBuilder().withLabels(labels).build())
              .withSpec(
                new PodSpecBuilder()
                  .withRestartPolicy("Never")
                  .withAutomountServiceAccountToken(false)
                  .withContainers(container)
                  .withVolumes(ManagedDatabases.authorityVolume(line))
                  .build()
              )
              .build()
          )
          .build()
      )
      .build()

  // ── Rehearsals ────────────────────────────────────────────────────────────

  private val Checked: String = "checked; its database host is being removed"

  /**
   * Every rehearsal of the project: a host made from its own at a moment, checked as a restore is,
   * timed, and asked to go once its report is kept. The host says when it ends whatever becomes of
   * the operator, and the cloud provider is the only one who removes it.
   */
  def rehearsals(
      world: World,
      entries: List[RehearsalEntry],
      current: Option[AnkkaProjectStatus]
  ): Outcome[RehearsalStatus] =
    val previous = current.toList.flatMap(_.rehearsals).map(r => r.name -> r).toMap
    val each     = entries.toVector.map(e => rehearsal(world, e, previous.get(e.name)))
    Outcome(each.flatMap(_._1), each.map(_._2).toList, each.exists(_._2.outcome == "Running"))

  def finished(status: RehearsalStatus): Boolean =
    Set("Completed", "Failed", "NotRemoved").contains(status.outcome)

  private def rehearsal(
      world: World,
      entry: RehearsalEntry,
      before: Option[RehearsalStatus]
  ): (Vector[Action], RehearsalStatus) =
    val startedAt = before.flatMap(_.startedAt).getOrElse(world.now.toString)
    val begun     = Try(Instant.parse(entry.requestedAt)).getOrElse(Instant.parse(startedAt))
    val expiresAt = begun.plusMillis(world.settings.backups.rehearsalTtl.toMillis)
    val running   = RehearsalStatus(entry.name, entry.targetTime, "Running", Some(startedAt))
    val elapsed   = Some(Duration.between(Instant.parse(startedAt), world.now).toSeconds)
    def host(from: String, remove: Boolean) = like(
      world,
      shared = false,
      ManagedDatabases.ownHostFor(
        world.project,
        world.settings,
        world.cloud,
        entry.name,
        HostPurpose.Rehearsal(from, entry.targetTime, expiresAt.toString, remove)
      )
    )
    def failed(why: String) =
      running.copy(outcome = "Failed", elapsedSeconds = elapsed, detail = Some(why))
    before match
      case Some(done) if finished(done) => Vector.empty -> done
      case _ if !world.own              => Vector.empty -> failed(OnTheSharedHost)
      case _                            =>
        world.hostOf(entry.line, shared = false) match
          case None =>
            Vector.empty -> running.copy(detail =
              Some(s"waiting for the database host of ${entry.line}")
            )
          case Some(from) =>
            before.filter(_.elapsedSeconds.isDefined) match
              case Some(checked) =>
                // Its report is kept: the host is asked to go, and the rehearsal ends when it has.
                val request = host(from, remove = true)
                Vector(Action.EnsureCloudResource(request)) -> (world.decide(request) match
                  case CloudPlan.Removed     => checked.copy(outcome = "Completed", detail = None)
                  case CloudPlan.Failed(why) => notRemoved(checked, why)
                  case _ if !world.now.isBefore(expiresAt.plus(ManagedBackups.Stale)) =>
                    notRemoved(checked, "the cloud provider has not said that it is gone")
                  case _ => checked)
              case None =>
                val request = host(from, remove = false)
                val ask     = Action.EnsureCloudResource(request)
                world.decide(request) match
                  case CloudPlan.Waiting(detail) =>
                    Vector(ask) -> running.copy(detail = said(detail, world.cloud))
                  case CloudPlan.Removed =>
                    Vector(ask) -> failed("its time to live passed before it was checked")
                  case CloudPlan.Failed(why) =>
                    Vector(Action.EnsureCloudResource(host(from, remove = true))) -> failed(why)
                  case CloudPlan.Ready(outputs, _, _, _) =>
                    val (actions, checked) = verify(
                      world,
                      entry.name,
                      entry.targetTime,
                      Recovery
                        .rehearsalNamespace(world.settings.namespacePrefix, world.projectId),
                      None,
                      outputs
                    )
                    checked match
                      case Verification.Waiting(why) =>
                        (ask +: actions) -> running.copy(detail = Some(why))
                      case Verification.Failed(why) =>
                        Vector(Action.EnsureCloudResource(host(from, remove = true))) -> failed(why)
                      case Verification.Done(services) =>
                        Vector(ask) -> running.copy(
                          elapsedSeconds = elapsed,
                          services = services,
                          detail = Some(Checked)
                        )

  private def notRemoved(checked: RehearsalStatus, why: String): RehearsalStatus =
    checked.copy(
      outcome = "NotRemoved",
      detail = Some(
        s"completed, and its database host was not removed: $why; it is removed when its time to " +
          "live passes"
      )
    )
