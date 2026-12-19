package ankka.operator

import ankka.core.PlatformVariables

/** Where an installation's project databases are made (feature 071). */
enum DatabaseBackend:
  /** CloudNativePG in the project's namespace, as every installation had before. */
  case Cluster

  /** A Postgres the cloud provider makes in the cloud account, asked for by cloud request. */
  case Managed

/**
 * The installation's database settings (feature 071, research R2). They say where a project's
 * '''first''' database is made and nothing about one already made: `ManagedDatabases.backendOf`
 * answers that from what exists.
 *
 * @param sharedClass
 *   the shared database host's size in a word the cloud provider knows; empty for its smallest
 * @param ownHosts
 *   whether a project may have a host of its own, which the control plane refuses when it may not
 */
final case class ManagedDatabaseSettings(
    backend: DatabaseBackend = DatabaseBackend.Cluster,
    sharedClass: String = "",
    sharedReplicas: Int = 0,
    sharedSynchronous: Boolean = false,
    ownHosts: Boolean = true
)

object ManagedDatabaseSettings:

  val inCluster: ManagedDatabaseSettings = ManagedDatabaseSettings()

  /** Each setting: its system property, then the variable the platform ConfigMap sets. */
  val Variables: Vector[(String, String)] = Vector(
    "ankka.operator.database.backend"            -> PlatformVariables.DatabaseBackend,
    "ankka.operator.database.class"              -> PlatformVariables.DatabaseClass,
    "ankka.operator.database.shared-replicas"    -> PlatformVariables.DatabaseSharedReplicas,
    "ankka.operator.database.shared-synchronous" -> PlatformVariables.DatabaseSharedSynchronous,
    "ankka.operator.database.own-hosts"          -> PlatformVariables.DatabaseOwnHosts
  )

  /**
   * Every setting read, and any that cannot be one refused at start naming it, as is a managed
   * backend with no cloud provider to make anything: a database that never comes is found by the
   * first member to deploy a service, who cannot mend it.
   */
  def read(
      lookup: (String, String) => Option[String],
      cloud: Option[CloudSettings]
  ): ManagedDatabaseSettings =
    val Vector(backend, cls, replicas, synchronous, own) = Variables.map(lookup.tupled): @unchecked
    def refuse(variable: String, value: String, may: String) =
      throw new IllegalArgumentException(s"$variable is '$value'; it must be $may")
    val where = backend match
      case None | Some("cluster") => DatabaseBackend.Cluster
      case Some("managed")        =>
        if cloud.isEmpty then
          throw new IllegalArgumentException(
            s"${PlatformVariables.DatabaseBackend} is managed, so ${PlatformVariables.CloudProvider} " +
              "must name a cloud provider: the operator makes nothing in a cloud account itself"
          )
        DatabaseBackend.Managed
      case Some(other) => refuse(PlatformVariables.DatabaseBackend, other, "cluster or managed")
    ManagedDatabaseSettings(
      backend = where,
      sharedClass = cls.getOrElse(""),
      sharedReplicas = replicas.fold(0)(value =>
        value.toIntOption
          .filter(_ >= 0)
          .getOrElse(refuse(PlatformVariables.DatabaseSharedReplicas, value, "0 or more"))
      ),
      sharedSynchronous = synchronous.fold(false)(value =>
        value.toBooleanOption
          .getOrElse(refuse(PlatformVariables.DatabaseSharedSynchronous, value, "true or false"))
      ),
      ownHosts = own.fold(true) {
        case "allowed" => true
        case "refused" => false
        case other     => refuse(PlatformVariables.DatabaseOwnHosts, other, "allowed or refused")
      }
    )
