package ankka.operator

import ankka.crd.{
  AnkkaProject,
  AnkkaService,
  AnkkaServiceSpec,
  CloudKinds,
  CloudResource,
  CloudResourceStatus,
  DatabaseHosts,
  Databases,
  ProjectDatabaseSpec
}
import ankka.operator.CloudRequests.{DatabaseAccess, HostPurpose, Keys, Requester}
import io.fabric8.kubernetes.api.model.apps.Deployment
import io.fabric8.kubernetes.api.model.{
  ConfigMap,
  ConfigMapBuilder,
  ConfigMapVolumeSourceBuilder,
  EnvFromSourceBuilder,
  EnvVarBuilder,
  KeyToPathBuilder,
  ObjectMetaBuilder,
  Secret,
  SecretBuilder,
  SecretEnvSourceBuilder,
  VolumeBuilder,
  VolumeMountBuilder
}

import scala.jdk.CollectionConverters.*

/** Where a service connects to a managed database, as its host's fulfilment says (R6). */
final case class ManagedHost(
    hostId: String,
    host: String,
    port: String,
    /** PEM: what the host's certificate is checked against before anything is sent. */
    authority: String,
    /** `verify-full` or `verify-ca`: what a client can check of this host. */
    verification: String
)

object ManagedHost:

  /** What a client can check of a host's certificate, and no less: never nothing. */
  val Verifications: Set[String] = Set("verify-full", "verify-ca")

  /** A ready host's outputs, or why a service cannot be sent to it. */
  def of(outputs: Map[String, String]): Either[String, ManagedHost] =
    def said(key: String) = outputs.get(key).filter(_.nonEmpty)
    val missing = Vector(Keys.HostId, Keys.Host, Keys.Port, Keys.Authority).filter(said(_).isEmpty)
    if missing.nonEmpty then
      Left(s"the cloud provider reported a database host with no ${missing.mkString(", ")}")
    else
      val verification = outputs.getOrElse(Keys.Verification, "")
      if !Verifications(verification) then
        Left(
          s"the cloud provider says the database host's certificate is checked by '$verification'; " +
            s"it must be ${Verifications.toVector.sorted.reverse.mkString(" or ")}"
        )
      else
        Right(
          ManagedHost(
            outputs(Keys.HostId),
            outputs(Keys.Host),
            outputs(Keys.Port),
            outputs(Keys.Authority),
            verification
          )
        )

/**
 * A project database made in the cloud account (feature 071), beside the CNPG path and never inside
 * it: which of the two a project is on, which database host, and what a pass makes of the cloud
 * provider's answers. Pure, as `Provisioning` and `ObjectStorage` are.
 */
object ManagedDatabases:

  /**
   * What there is of a project's database, read before anything is decided of it. The first field
   * is what the operator itself last reported; the rest are objects it can neither delete nor lose
   * without the data going too, which is what makes them the record when a status is gone.
   */
  final case class Observed(
      reportedBackend: Option[String] = None,
      reportedHost: Option[String] = None,
      /** A CNPG `Cluster` `ankka-db` is in the project's namespace. */
      clusterExists: Boolean = false,
      /** A `database` request is written for some service of the project. */
      databaseRequested: Boolean = false,
      /** The project has asked the cloud provider for a host of its own. */
      ownHostRequested: Boolean = false
  ):
    /** The project has a managed database, or has asked for one on a host that is ready. */
    def provisioned: Boolean = databaseRequested || reportedBackend.isDefined

  /**
   * Which backend a project's database is on (R3): where it was made, and only for a project with
   * none yet, where the installation says new ones go. The setting is one edit of a ConfigMap; it
   * must never move a database, or leave one behind and make another.
   */
  def backendOf(observed: Observed, settings: Settings): DatabaseBackend =
    observed.reportedBackend.flatMap(parse) match
      case Some(reported)                     => reported
      case None if observed.clusterExists     => DatabaseBackend.Cluster
      case None if observed.databaseRequested => DatabaseBackend.Managed
      case None                               => settings.databases.backend

  private def parse(word: String): Option[DatabaseBackend] = word match
    case ankka.crd.DatabaseBackends.Cluster => Some(DatabaseBackend.Cluster)
    case ankka.crd.DatabaseBackends.Managed => Some(DatabaseBackend.Managed)
    case _                                  => None

  /** Whether a managed project is on a host of its own, by the same order: `true` when it is. */
  def ownHost(project: Option[ProjectDatabaseSpec], observed: Observed): Boolean =
    observed.reportedHost match
      case Some(reported) => reported == DatabaseHosts.Own
      case None           =>
        observed.ownHostRequested || project.flatMap(_.host).contains(DatabaseHosts.Own)

  /** What a project in another location than the shared host's is told (R4). */
  val NeedsOwnHost: String =
    "a project in a location of its own needs a database host of its own"

  /**
   * Why nothing is asked for at all: the shared host is in the installation's location, and a
   * project that named another one named it for where its data may be.
   */
  def refusal(
      ownHost: Boolean,
      projectLocation: Option[String],
      cloud: CloudSettings
  ): Option[String] =
    Option.when(!ownHost && projectLocation.exists(_ != cloud.location))(NeedsOwnHost)

  /** Reads what `Observed` says, in three calls whatever the project holds. */
  def observe(
      namespace: String,
      projectId: String,
      project: Option[AnkkaProject],
      executor: Executor
  ): Observed =
    val reported = project.flatMap(p => Option(p.getStatus)).flatMap(_.database)
    val requests = executor.observeCloudResources(namespace)
    Observed(
      reportedBackend = reported.flatMap(_.backend),
      reportedHost = reported.flatMap(_.host),
      clusterExists = executor.clusterExists(namespace, Databases.Line),
      databaseRequested = requests.values.exists(_.spec.exists(_.kind == CloudKinds.Database)),
      ownHostRequested = requests.contains(Databases.projectHostRequest(projectId, Databases.Line))
    )

  /** Why a managed project's services are held on an installation that names no provider now. */
  val NoProvider: String =
    "its database is in the cloud account, and the installation names no cloud provider " +
      s"(${ankka.core.PlatformVariables.CloudProvider})"

  /**
   * A service's pass on an installation that stopped naming its cloud provider: nothing is asked
   * and nothing is made in the cluster in its place, which would be an empty database beside the
   * service's own (FR-001). Instances that run go on running.
   */
  def withoutProvider(line: String): Pass =
    Pass(
      ProvisioningPlan.Failed(Vector(NoProvider)),
      line,
      Vector.empty,
      None,
      0L,
      unacknowledged = false
    )

  /** What a service waits for when nothing has answered for the acknowledgement bound. */
  def unanswered(provider: String): String = s"no cloud provider for $provider has answered"

  val WaitingForDatabase: String   = "waiting for its database"
  val WaitingForCredential: String = "waiting for its database credential"

  def waitingForHost(detail: Option[String]): String =
    "waiting for its database host" + detail.filter(_.nonEmpty).fold("")(d => s": $d")

  /**
   * What to do about one service's managed database, from the cloud provider's answers to its three
   * requests, each `None` while the one before it has not been answered and so it is not written.
   *
   * Ready is all three, the credential at the generation asked: a service is never sent to a
   * database it has no login for, and one issued again holds the rollout until it is in place.
   */
  def decide(
      provider: String,
      refused: Option[String],
      host: CloudPlan,
      database: Option[CloudPlan],
      credential: Option[CloudPlan],
      credentialGeneration: Long
  ): ProvisioningPlan =
    def waiting(why: String) = ProvisioningPlan.Waiting(false, false, false, Some(why))
    def failed(why: String)  = ProvisioningPlan.Failed(Vector(why))
    def because(what: String, detail: Option[String]) = waiting(
      if detail.contains(CloudProvisioning.unanswered(provider)) then unanswered(provider)
      else detail.filter(_.nonEmpty).fold(what)(d => s"$what: $d")
    )
    // model:start credential.decide
    (refused, host, database, credential) match
      case (Some(why), _, _, _)                       => failed(why)
      case (_, CloudPlan.Failed(why), _, _)           => failed(why)
      case (_, CloudPlan.Removed, _, _)               => failed("its database host was removed")
      case (_, CloudPlan.Waiting(detail), _, _)       => because(waitingForHost(None), detail)
      case (_, _, Some(CloudPlan.Failed(why)), _)     => failed(why)
      case (_, _, Some(CloudPlan.Waiting(detail)), _) => because(WaitingForDatabase, detail)
      case (_, _, _, Some(CloudPlan.Failed(why)))     => failed(why)
      case (_, _, _, Some(CloudPlan.Waiting(detail))) => because(WaitingForCredential, detail)
      case (_, _, Some(made: CloudPlan.Ready), Some(login: CloudPlan.Ready)) =>
        if login.credentialGeneration.exists(_ >= credentialGeneration) then
          ProvisioningPlan.Ready(recovered = made.recovered)
        else waiting(WaitingForCredential)
      case (_, _, Some(_: CloudPlan.Ready), _) => waiting(WaitingForCredential)
      case _                                   => waiting(WaitingForDatabase)
    // model:end credential.decide

  // ── What is asked ─────────────────────────────────────────────────────────

  /** Whether a service is given a database by the platform at all, on either backend. */
  def provisions(spec: AnkkaServiceSpec): Boolean =
    spec.provisionDatabase && spec.hosting != Rendering.WebHosting && spec.database != "none"

  /** Where a line's host request is, shared or the project's own: its namespace and its name. */
  def hostRequestAt(
      own: Boolean,
      namespace: String,
      projectId: String,
      line: String
  ): (String, String) =
    if own then namespace        -> Databases.projectHostRequest(projectId, line)
    else Names.OperatorNamespace -> Databases.sharedHostRequest(line)

  /**
   * The shared database host (FR-016): one for the installation, by name, so every pass of every
   * project asks for the same one in the same words, and a second asks for nothing new.
   */
  def sharedHost(settings: Settings, cloud: CloudSettings): CloudResource =
    sharedHostFor(settings, cloud, Databases.Line, HostPurpose.Shared)

  /** The shared host on any line: a restore of it is its size, and the installation's as it is. */
  def sharedHostFor(
      settings: Settings,
      cloud: CloudSettings,
      line: String,
      purpose: HostPurpose
  ): CloudResource =
    CloudRequests.databaseHost(
      cloud,
      Requester.SharedDatabases,
      line,
      purpose,
      cloud.location,
      settings.databases.sharedClass,
      settings.databases.sharedReplicas,
      settings.databases.sharedSynchronous && settings.databases.sharedReplicas > 0,
      settings.backups.retentionDays
    )

  /** A database host of the project's own, of its class, in its location when it names one. */
  def projectHost(project: AnkkaProject, settings: Settings, cloud: CloudSettings): CloudResource =
    ownHostFor(project, settings, cloud, Databases.Line, HostPurpose.Project)

  /** A host of the project's own on any line: a restore's and a rehearsal's are its size too. */
  def ownHostFor(
      project: AnkkaProject,
      settings: Settings,
      cloud: CloudSettings,
      line: String,
      purpose: HostPurpose
  ): CloudResource =
    val spec     = project.getSpec
    val database = spec.database.getOrElse(ProjectDatabaseSpec())
    // A rehearsal is checked and gone: it is never written to, so it has no replica to pay for.
    val replicas = purpose match
      case _: HostPurpose.Rehearsal => 0
      case _                        => database.replicas
    CloudRequests.databaseHost(
      cloud,
      Requester.of(project),
      line,
      purpose,
      spec.bucketLocation.filter(_.nonEmpty).getOrElse(cloud.location),
      database.hostClass.getOrElse(""),
      replicas,
      database.synchronous && replicas > 0,
      retentionDays(Some(database), settings)
    )

  /**
   * A host's request as it is to be, keeping what a host is made with once and for all: its class
   * and where it is. The installation's class and a project's location go on being settings after
   * that, for what is made next, and a provider refuses either changed on a host it has made, which
   * would hold back every service on it. One that was never made may still ask otherwise.
   */
  def keeping(request: CloudResource, seen: Option[CloudObservation]): CloudResource =
    val made = seen
      .filter(_.status.exists { s =>
        s.outputs.nonEmpty || (s.phase != CloudKinds.Failed && s.observedGeneration.isDefined)
      })
      .flatMap(_.spec)
    made.foreach { was =>
      val kept = was.parameters.view.filterKeys(Set(Keys.Class, Keys.Location)).toMap
      request.setSpec(request.getSpec.copy(parameters = request.getSpec.parameters ++ kept))
    }
    request

  /** The installation's window, or the project's when it asked for a longer one (FR-021). */
  def retentionDays(database: Option[ProjectDatabaseSpec], settings: Settings): Int =
    database
      .flatMap(_.retentionDays)
      .fold(settings.backups.retentionDays)(math.max(_, settings.backups.retentionDays))

  // ── One service's pass ────────────────────────────────────────────────────

  /**
   * What one pass of a service on a managed database found and will ask (R3, R11): the plan, the
   * requests as they are to be, and where the service connects once the cloud provider has said.
   */
  final case class Pass(
      plan: ProvisioningPlan,
      line: String,
      requests: Vector[CloudResource],
      host: Option[ManagedHost],
      /** The generation of the login the provider says is in place. */
      credentialGeneration: Long,
      /** A request of this pass that no provider has read as it is. */
      unacknowledged: Boolean
  ):
    def ready: Boolean = plan match
      case _: ProvisioningPlan.Ready => true
      case _                         => false

  /**
   * @param hostRequest
   *   the line's host request: rendered by this pass on the line a project began on, and only read
   *   on a restore's, which the project's pass renders
   * @param observe
   *   what the cluster holds of a request, by namespace and name
   */
  def pass(
      resource: AnkkaService,
      cloud: CloudSettings,
      line: String,
      hostAt: (String, String),
      hostRequest: Option[CloudResource],
      refused: Option[String],
      observe: (String, String) => Option[CloudObservation],
      now: java.time.Instant
  ): Pass =
    val spec      = resource.getSpec
    val namespace = resource.getMetadata.getNamespace
    val by        = Requester.of(resource)
    // Only the provider's name is read of the request a plan is decided for.
    val asked = hostRequest.getOrElse(
      CloudResource(hostAt._1, hostAt._2, ankka.crd.CloudResourceSpec(provider = cloud.provider))
    )
    def answered(request: CloudResource, at: (String, String)) =
      val seen = observe.tupled(at)
      seen -> CloudProvisioning.decide(request, seen, now, cloud.acknowledgementBound)
    if refused.isDefined then
      val plan = decide(cloud.provider, refused, CloudPlan.Waiting(None), None, None, 1L)
      Pass(plan, line, Vector.empty, None, 0L, unacknowledged = false)
    else
      val (hostSeen, answeredPlan) = answered(asked, hostAt)
      // A change asked of the host, or one the provider refuses, is the host's and not this
      // service's: one that has its login goes on being served where the host last was.
      val served = observe(namespace, by.name(Databases.credentialRequest(line)))
        .flatMap(_.status)
        .exists(_.credentialGeneration.isDefined)
      val hostPlan = answeredPlan match
        case _: (CloudPlan.Waiting | CloudPlan.Failed) if served =>
          ManagedBackups
            .facts(hostSeen)
            .fold(answeredPlan)(CloudPlan.Ready(_, recovered = false, credentialGeneration = None))
        case plan => plan
      val host = hostPlan match
        case CloudPlan.Ready(outputs, _, _, _) => Some(ManagedHost.of(outputs))
        case _                                 => None
      // A host no service can be sent to is refused as the provider's own refusal is.
      val believed     = host.flatMap(_.left.toOption).fold(hostPlan)(CloudPlan.Failed(_))
      val made         = host.flatMap(_.toOption)
      val name         = Databases.name(spec.projectId, spec.serviceName)
      val database     = made.map(h => CloudRequests.database(cloud, by, line, h.hostId, name))
      val databaseSeen = database.map(r => answered(r, namespace -> r.getMetadata.getName))
      val login        = databaseSeen
        .collect { case (_, _: CloudPlan.Ready) => made.get }
        .map(h =>
          CloudRequests.databaseCredential(
            cloud,
            by,
            line,
            h.hostId,
            Vector(name),
            DatabaseAccess.Own,
            Databases.loginSecret(spec.serviceName, line),
            spec.databaseCredentialGeneration
          )
        )
      val loginSeen = login.map(r => answered(r, namespace -> r.getMetadata.getName))
      val seen      = Vector(Some(hostSeen), databaseSeen.map(_._1), loginSeen.map(_._1)).flatten
      Pass(
        plan = decide(
          cloud.provider,
          None,
          believed,
          databaseSeen.map(_._2),
          loginSeen.map(_._2),
          spec.databaseCredentialGeneration + 1L
        ),
        line = line,
        requests = hostRequest.toVector ++ database ++ login,
        host = made,
        credentialGeneration = loginSeen
          .map(_._2)
          .collect { case r: CloudPlan.Ready => r.credentialGeneration }
          .flatten
          .getOrElse(0L),
        unacknowledged = seen.exists(!_.exists(_.acknowledged))
      )

  // ── What is applied ───────────────────────────────────────────────────────

  /**
   * The requests, and what the operator itself can write once the host has said where it is: where
   * the service's database is, what its certificate is checked against, and the schema. The login
   * is never among them: the cloud provider writes it, and nobody reads it back.
   */
  def actions(spec: AnkkaServiceSpec, namespace: String, pass: Pass): Vector[Action] =
    pass.requests.map(Action.EnsureCloudResource(_)) ++ pass.host.toVector.flatMap { host =>
      // Where the database is, is written once and says the host the project began on; a switched
      // service is told its own on its pod, as in the cluster.
      Option
        .when(pass.line == Databases.Line)(
          Action.EnsureCredentials(locationSecret(spec, namespace, host))
        )
        .toVector ++ Vector(
        Action.EnsureDatabaseAuthority(
          authorityConfigMap(namespace, spec.projectId, pass.line, host)
        ),
        Action.EnsureSchemaConfig(CnpgRendering.schemaConfigMap(namespace))
      )
    }

  /**
   * `<service>-db`: where the database is, and nothing a person may not see. It says the line too:
   * in the cluster the runtime reads that from the host's name, `ankka-db-rw`, and a managed host's
   * says nothing, so every message would carry a random id and one published again after a restore
   * another.
   */
  def locationSecret(spec: AnkkaServiceSpec, namespace: String, host: ManagedHost): Secret =
    new SecretBuilder()
      .withMetadata(
        new ObjectMetaBuilder()
          .withNamespace(namespace)
          .withName(CnpgRendering.credentialSecretName(spec.serviceName))
          .withLabels(Labels.identity(spec.projectId, spec.serviceName).asJava)
          .build()
      )
      .withType("Opaque")
      .withStringData(
        Map(
          "ANKKA_DB_HOST" -> host.host,
          "ANKKA_DB_PORT" -> host.port,
          "ANKKA_DB_NAME" -> Databases.name(spec.projectId, spec.serviceName),
          "ANKKA_DB_LINE" -> Databases.Line
        ).asJava
      )
      .build()

  def authorityConfigMap(
      namespace: String,
      projectId: String,
      line: String,
      host: ManagedHost
  ): ConfigMap =
    new ConfigMapBuilder()
      .withMetadata(
        new ObjectMetaBuilder()
          .withNamespace(namespace)
          .withName(Databases.authorityConfigMap(line))
          .withLabels(
            Map(
              Labels.ManagedByKey -> Labels.ManagedByAnkka,
              Labels.ProjectKey   -> projectId
            ).asJava
          )
          .build()
      )
      .withData(Map("ca.crt" -> host.authority).asJava)
      .build()

  /** The volume and path the host's authority is read at, by a service and by a verification. */
  val AuthorityVolume: String = "ankka-database-ca"

  def authorityVolume(line: String) =
    new VolumeBuilder()
      .withName(AuthorityVolume)
      .withConfigMap(
        new ConfigMapVolumeSourceBuilder()
          .withName(Databases.authorityConfigMap(line))
          .withItems(new KeyToPathBuilder().withKey("ca.crt").withPath("ca.crt").build())
          .build()
      )
      .build()

  def authorityMount =
    new VolumeMountBuilder()
      .withName(AuthorityVolume)
      .withMountPath(ZeroTrust.DatabaseCaMount)
      .withReadOnly(true)
      .build()

  /**
   * How a container checks the host and which line it is on: paths and names, never a secret. A
   * service on a restore's host is told where that host is as literals, which beat the same names
   * from its Secret.
   */
  def environment(line: String, host: ManagedHost): Vector[(String, String)] =
    Vector(
      "ANKKA_DB_SSL_MODE"      -> host.verification,
      "ANKKA_DB_SSL_ROOT_CERT" -> s"${ZeroTrust.DatabaseCaMount}/ca.crt"
    ) ++ (
      if line == Databases.Line then Vector.empty
      else
        Vector(
          "ANKKA_DB_HOST" -> host.host,
          "ANKKA_DB_PORT" -> host.port,
          "ANKKA_DB_LINE" -> line
        )
    )

  /** The two Secrets a service's containers read its database from, whole. */
  def secrets(serviceName: String, line: String) =
    Vector(
      CnpgRendering.credentialSecretName(serviceName),
      Databases.loginSecret(serviceName, line)
    ).map(name =>
      new EnvFromSourceBuilder()
        .withSecretRef(new SecretEnvSourceBuilder().withName(name).build())
        .build()
    )

  def variables(line: String, host: ManagedHost) =
    environment(line, host).map((name, value) =>
      new EnvVarBuilder().withName(name).withValue(value).build()
    )

  /**
   * A Deployment rendered as for a service that has no database of the platform's, given this one:
   * the platform's container and the schema step read where it is, the login and the authority, and
   * the pod template says which generation of the login is in place. Nothing of it names a client
   * certificate, which a managed database would not know.
   */
  def attach(deployment: Deployment, spec: AnkkaServiceSpec, pass: Pass): Deployment =
    pass.host.foreach { host =>
      val template = deployment.getSpec.getTemplate
      val pod      = template.getSpec
      pod.getContainers.asScala.filter(_.getName == Names.container(spec.serviceName)).foreach {
        container =>
          container.setEnvFrom(
            (container.getEnvFrom.asScala.toVector ++ secrets(spec.serviceName, pass.line)).asJava
          )
          container.setEnv(
            (container.getEnv.asScala.toVector ++ variables(pass.line, host)).asJava
          )
          container.setVolumeMounts(
            (container.getVolumeMounts.asScala.toVector :+ authorityMount).asJava
          )
      }
      pod.setInitContainers(
        (Option(pod.getInitContainers).toVector.flatMap(_.asScala) :+
          SchemaInit.managedContainer(spec.serviceName, pass.line, host)).asJava
      )
      pod.setVolumes(
        (Vector(SchemaInit.volume(), authorityVolume(pass.line)) ++
          pod.getVolumes.asScala.toVector).asJava
      )
      val annotations =
        Option(template.getMetadata.getAnnotations).map(_.asScala.toMap).getOrElse(Map.empty)
      template.getMetadata.setAnnotations(
        (annotations +
          (Labels.DatabaseCredentialKey -> pass.credentialGeneration.toString)).asJava
      )
    }
    deployment

  // ── What wakes whom ───────────────────────────────────────────────────────

  /**
   * Whether a change of a database host's answer is one a service waits for. A provider writes a
   * host's outputs every few minutes with nothing new but its backups' facts, which a project
   * reports and no service reads: every service of every project would be reconciled for each.
   */
  def changesForServices(before: CloudResource, now: CloudResource): Boolean =
    def read(r: CloudResource) =
      val status = Option(r.getStatus).getOrElse(CloudResourceStatus())
      (
        status.observedGeneration,
        status.phase,
        status.detail,
        status.outputs.view.filterKeys(ServiceFacts).toMap
      )
    before.getSpec != now.getSpec || read(before) != read(now)

  private val ServiceFacts: Set[String] =
    Set(Keys.HostId, Keys.Host, Keys.Port, Keys.Authority, Keys.Verification)

  def isHost(request: CloudResource): Boolean =
    Option(request.getSpec).exists(_.kind == CloudKinds.DatabaseHost)
