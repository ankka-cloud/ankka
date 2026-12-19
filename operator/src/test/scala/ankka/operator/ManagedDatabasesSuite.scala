package ankka.operator

import ankka.crd.ProjectDatabaseSpec

import scala.concurrent.duration.DurationInt

/**
 * Where a project's database is and what a pass makes of the cloud provider's answers (feature 071,
 * research R3 and data-model.md's table): no fake and no cluster, as `CloudProvisioningSuite`.
 */
class ManagedDatabasesSuite extends munit.FunSuite:
  import ManagedDatabases.*

  private val cloud   = CloudSettings("gcp", "acct", "london", None, 2.minutes, 1.hour)
  private val cluster = Settings.default.copy(cloud = Some(cloud))
  private val managed =
    cluster.copy(databases = ManagedDatabaseSettings(backend = DatabaseBackend.Managed))

  // ── Which backend (R3) ────────────────────────────────────────────────────

  test("a project with no database yet goes where the installation says") {
    assertEquals(backendOf(Observed(), managed), DatabaseBackend.Managed)
    assertEquals(backendOf(Observed(), cluster), DatabaseBackend.Cluster)
  }

  test("a project database stays where it was made, whichever way the setting is changed") {
    for settings <- Vector(cluster, managed) do
      assertEquals(
        backendOf(Observed(clusterExists = true), settings),
        DatabaseBackend.Cluster,
        "a CNPG cluster exists"
      )
      assertEquals(
        backendOf(Observed(databaseRequested = true), settings),
        DatabaseBackend.Managed,
        "a database was asked of the cloud provider"
      )
      for (word, backend) <- Vector(
          "cluster" -> DatabaseBackend.Cluster,
          "managed" -> DatabaseBackend.Managed
        )
      do assertEquals(backendOf(Observed(reportedBackend = Some(word)), settings), backend)
  }

  test("what was reported is believed before what is found") {
    // A rehearsal or a leftover may put an object where the project's own would be.
    assertEquals(
      backendOf(Observed(reportedBackend = Some("managed"), clusterExists = true), cluster),
      DatabaseBackend.Managed
    )
    assertEquals(
      backendOf(Observed(reportedBackend = Some("cluster"), databaseRequested = true), managed),
      DatabaseBackend.Cluster
    )
  }

  test("a status that names no backend the operator knows is read past") {
    assertEquals(
      backendOf(Observed(reportedBackend = Some("elsewhere"), clusterExists = true), managed),
      DatabaseBackend.Cluster
    )
  }

  // ── Which host (R3) ───────────────────────────────────────────────────────

  private val asksOwn    = Some(ProjectDatabaseSpec(host = Some("own")))
  private val asksShared = Some(ProjectDatabaseSpec(host = Some("shared")))

  test("a project that asked for nothing is on the shared host, and one that asked is on its own") {
    assertEquals(ownHost(None, Observed()), false)
    assertEquals(ownHost(Some(ProjectDatabaseSpec()), Observed()), false)
    assertEquals(ownHost(asksShared, Observed()), false)
    assertEquals(ownHost(asksOwn, Observed()), true)
  }

  test("a project's host is the one reported, then the one asked for, then the one set") {
    assertEquals(ownHost(asksOwn, Observed(reportedHost = Some("shared"))), false)
    assertEquals(
      ownHost(None, Observed(reportedHost = Some("shared"), ownHostRequested = true)),
      false
    )
    assertEquals(ownHost(None, Observed(reportedHost = Some("own"))), true)
    assertEquals(ownHost(asksShared, Observed(ownHostRequested = true)), true)
  }

  // ── A location of the project's own (R4) ──────────────────────────────────

  test("a project in a location of its own is refused the shared host, and no other is") {
    assertEquals(refusal(ownHost = false, Some("frankfurt"), cloud), Some(NeedsOwnHost))
    assertEquals(refusal(ownHost = true, Some("frankfurt"), cloud), None)
    assertEquals(refusal(ownHost = false, Some("london"), cloud), None)
    assertEquals(refusal(ownHost = false, None, cloud), None)
  }

  // ── The table of a service's database ─────────────────────────────────────

  private def ready(generation: Option[Long] = None, recovered: Boolean = false) =
    CloudPlan.Ready(Map.empty, recovered, generation)

  private def plan(
      host: CloudPlan,
      database: Option[CloudPlan] = None,
      credential: Option[CloudPlan] = None,
      refused: Option[String] = None,
      asked: Long = 1L
  ) = decide("gcp", refused, host, database, credential, asked)

  private def said(p: ProvisioningPlan): String = p match
    case ProvisioningPlan.Waiting(false, false, false, Some(detail)) => detail
    case other => fail(s"expected a wait that needs nothing of CNPG's, got $other")

  test("a project that needs a host of its own and has none is failed, whatever else is there") {
    assertEquals(
      plan(ready(), Some(ready()), Some(ready(Some(1))), refused = Some(NeedsOwnHost)),
      ProvisioningPlan.Failed(
        Vector("a project in a location of its own needs a database host of its own")
      )
    )
  }

  test("a host nobody has answered for says which cloud provider has not") {
    val silent = CloudPlan.Waiting(Some(CloudProvisioning.unanswered("gcp")))
    assertEquals(said(plan(silent)), "no cloud provider for gcp has answered")
  }

  test("a host being made is waited for, with the provider's detail") {
    assertEquals(
      said(plan(CloudPlan.Waiting(Some("making a host, about 8 minutes")))),
      "waiting for its database host: making a host, about 8 minutes"
    )
    assertEquals(said(plan(CloudPlan.Waiting(None))), "waiting for its database host")
  }

  test("a host that failed fails the service, in the provider's words") {
    assertEquals(
      plan(CloudPlan.Failed("no class 'colossal'")),
      ProvisioningPlan.Failed(Vector("no class 'colossal'"))
    )
  }

  test("a kind the provider does not implement is carried word for word, whichever it is") {
    val words = "kind database is not implemented by ankka-gcp 0.1.0"
    assertEquals(
      plan(ready(), Some(CloudPlan.Failed(words))),
      ProvisioningPlan.Failed(Vector(words))
    )
    assertEquals(
      plan(ready(), Some(ready()), Some(CloudPlan.Failed(words))),
      ProvisioningPlan.Failed(Vector(words))
    )
  }

  test("a ready host with no database yet waits for the database") {
    assertEquals(said(plan(ready())), "waiting for its database")
    assertEquals(
      said(plan(ready(), Some(CloudPlan.Waiting(Some("making the owner"))))),
      "waiting for its database: making the owner"
    )
  }

  test("a made database with no login yet waits for the database credential") {
    assertEquals(said(plan(ready(), Some(ready()))), "waiting for its database credential")
    assertEquals(
      said(plan(ready(), Some(ready()), Some(CloudPlan.Waiting(None)))),
      "waiting for its database credential"
    )
  }

  test("a login at an older generation than the one asked is waited for") {
    assertEquals(
      said(plan(ready(), Some(ready()), Some(ready(Some(1L))), asked = 2L)),
      "waiting for its database credential"
    )
    assertEquals(
      said(plan(ready(), Some(ready()), Some(ready(None)))),
      "waiting for its database credential",
      "a report that names no generation says nothing is in place"
    )
  }

  test("all three ready is provisioned, or recovered when the database was already there") {
    assertEquals(
      plan(ready(), Some(ready()), Some(ready(Some(2L))), asked = 2L),
      ProvisioningPlan.Ready(recovered = false)
    )
    assertEquals(
      plan(ready(recovered = true), Some(ready()), Some(ready(Some(1L), recovered = true))),
      ProvisioningPlan.Ready(recovered = false),
      "a shared host found again is not this service's database found again"
    )
    assertEquals(
      plan(ready(), Some(ready(recovered = true)), Some(ready(Some(1L)))),
      ProvisioningPlan.Ready(recovered = true)
    )
  }

  // ── What a host's fulfilment says ─────────────────────────────────────────

  private val outputs = Map(
    "hostId"       -> "h-1",
    "host"         -> "10.0.0.5",
    "port"         -> "5432",
    "authority"    -> "PEM",
    "serverName"   -> "",
    "verification" -> "verify-ca"
  )

  test("a host is read as its fulfilment says") {
    assertEquals(
      ManagedHost.of(outputs),
      Right(ManagedHost("h-1", "10.0.0.5", "5432", "PEM", "verify-ca"))
    )
  }

  test("a host that cannot be checked, or is not all there, is no host to send a login to") {
    for word <- Vector("require", "disable", "") do
      val refused = ManagedHost.of(outputs + ("verification" -> word))
      assert(refused.left.exists(_.contains("verify-full or verify-ca")), s"$word: $refused")
    for key <- Vector("hostId", "host", "port", "authority") do
      assert(ManagedHost.of(outputs - key).left.exists(_.contains(key)), key)
  }
