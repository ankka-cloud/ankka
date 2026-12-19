package ankka.operator

import ankka.crd.{DatabaseHosts, ProjectDatabaseSpec}
import ankka.operator.CloudRequests.Keys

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
  )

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
