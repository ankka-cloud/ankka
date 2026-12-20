package ankka.controlplane

import scala.concurrent.duration.{DurationInt, FiniteDuration}

/**
 * `features/databases-managed/` on k3s (feature 071): the control plane and the operator in this
 * JVM on an installation whose database backend is managed, with no Postgres operator in the
 * cluster, and the scripted cloud provider answering under the shipped grant with a real Postgres
 * behind each database host it makes (`PostgresInCluster`). What a service holds is read through
 * the service itself.
 *
 * Every scenario begins on an installation that has never had a database: its projects are its own,
 * and the shared host an earlier one had is gone, taken away by the suite and by nothing it tests.
 *
 * With `-Dankka.cloud.external=<kubeconfig>` it starts no k3s and no scripted provider and runs
 * against that cluster's own; a step that marks a host, scripts a failure or reads the scripted
 * provider's records is then skipped, and a real provider's suite makes the moment by waiting.
 * Disable with `-Dankka.cluster.tests=off`.
 */
class ManagedDatabaseClusterFeatures extends ManagedDatabaseSteps("../features/databases-managed"):

  override val munitTimeout: FiniteDuration = 25.minutes

  override def munitIgnore: Boolean =
    external.isEmpty && sys.props.get("ankka.cluster.tests").contains("off")

  override protected def ranElsewhere: Map[String, String] = Map(
    "a database host has no address outside the installation's network" ->
      ("ankka-gcp's run of this suite against a cloud account; here the host is a ClusterIP, and " +
        "the contract's private address is the provider page's"),
    "a member who is not an owner rehearses a managed project database once a day, and an owner as they ask" ->
      "ProjectDatabaseSettingsSuite, over the routes: what is refused never reaches a cluster"
  )
