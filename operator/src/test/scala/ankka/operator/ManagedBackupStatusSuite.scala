package ankka.operator

import ankka.crd.{
  AnkkaProject,
  AnkkaProjectSpec,
  AnkkaService,
  AnkkaServiceSpec,
  CloudResourceStatus,
  ProjectDatabaseSpec
}

import java.time.Instant
import scala.concurrent.duration.DurationInt

/**
 * What a project's status says of a managed database host (feature 071, research R9 and R13): the
 * fulfilment's facts in feature 041's shapes, and what is said when the facts stop coming.
 */
class ManagedBackupStatusSuite extends munit.FunSuite:

  private val now = Instant.parse("2026-12-19T12:00:00Z")

  private val facts = Map(
    "hostId"            -> "h-1",
    "instances"         -> "2",
    "readyInstances"    -> "1",
    "synchronous"       -> "true",
    "backups"           -> "on",
    "lastBaseBackup"    -> "2026-12-19T02:00:00Z",
    "firstRestorable"   -> "2026-12-01T00:00:00Z",
    "lastRestorable"    -> "2026-12-19T11:59:00Z",
    "archiveLagSeconds" -> "60",
    "reportedAt"        -> "2026-12-19T11:58:00Z"
  )

  private def line(changed: (String, String)*) =
    ManagedBackups.line("ankka-db", facts ++ changed.toMap, now)

  test("a host whose backups are on is backed up, with the moments it can be restored to") {
    val l = line()
    assertEquals(l.phase, "BackingUp")
    assertEquals(l.failing, None)
    assertEquals(l.lastBaseBackup, Some("2026-12-19T02:00:00Z"))
    assertEquals(l.firstRestorable, Some("2026-12-01T00:00:00Z"))
    assertEquals(l.lastRestorable, Some("2026-12-19T11:59:00Z"))
    assertEquals(l.archiveLagSeconds, Some(60.0))
  }

  test("failing backups say why, as the cloud provider said it") {
    val l = line("backups" -> "failing", "backupDetail" -> "the archive is full")
    assertEquals(l.phase -> l.failing, "Failing" -> Some("the archive is full"))
    assertEquals(line("backups" -> "failing").failing, Some("the cloud provider gave no reason"))
  }

  test("a cloud that does not say how far behind its archive is leaves it unsaid") {
    val l = line("archiveLagSeconds" -> "")
    assertEquals(l.phase, "BackingUp")
    assertEquals(l.archiveLagSeconds, None)
  }

  test("a host not yet backed up is not said to be") {
    assertEquals(line("lastBaseBackup" -> "").phase, "NotBackedUp")
  }

  test("a provider that stopped reporting is said to have, whatever it last said") {
    // Without this, one that died after saying "on" shows a project backed up for ever.
    val at    = now.minusSeconds(15 * 60 + 1).toString
    val stale = line("reportedAt" -> at)
    assertEquals(stale.phase, "Failing")
    assertEquals(stale.failing, Some(s"the cloud provider last reported at $at"))
    assertEquals(line("reportedAt" -> now.minusSeconds(15 * 60).toString).phase, "BackingUp")
    assertEquals(line("reportedAt" -> "").phase, "Failing")
  }

  // ── A project's whole status ──────────────────────────────────────────────

  private val cloud    = CloudSettings("gcp", "acct", "london", None, 2.minutes, 1.hour)
  private val settings = Settings.default.copy(
    cloud = Some(cloud),
    databases = ManagedDatabaseSettings(DatabaseBackend.Managed, sharedReplicas = 1)
  )

  private def status(
      own: Boolean,
      provisioned: Boolean = true,
      database: Option[ProjectDatabaseSpec] = None,
      location: Option[String] = None,
      host: Option[CloudResourceStatus] = Some(
        CloudResourceStatus(Some(1L), "Ready", outputs = facts)
      ),
      services: Int = 1
  ) =
    val project = AnkkaProject(
      "ankka-bank",
      "bank",
      AnkkaProjectSpec(projectId = "bank", database = database, bucketLocation = location)
    )
    val at =
      if own then "ankka-bank" -> "bank.database-host"
      else "ankka-operator"    -> "platform.database-host"
    val world = ManagedRecovery.World(
      project,
      settings,
      cloud,
      own,
      (1 to services).toVector.map(n =>
        AnkkaService("ankka-bank", s"s$n", AnkkaServiceSpec("bank", s"s$n", image = "i"))
      ),
      (ns, name) =>
        Option.when((ns, name) == at)(CloudObservation(1L, now, host)).filter(_ => host.isDefined),
      (_, _) => JobState.Absent,
      now
    )
    ProjectReconciler.managed(world, provisioned, None).backups

  test("a project says it is managed and which host it is on, once it has a database") {
    for (own, word) <- Vector(true -> "own", false -> "shared") do
      val database = status(own).database.get
      assertEquals(database.backend, Some("managed"))
      assertEquals(database.host, Some(word))
      assertEquals(database.instances -> database.readyInstances, 2 -> 1)
      assertEquals(database.synchronous, true)
    val before = status(own = true, provisioned = false).database.get
    assertEquals(before.backend -> before.host, None -> None, "nothing is settled yet")
  }

  test("what was asked for is beside what was made") {
    val own = status(own = true, database = Some(ProjectDatabaseSpec(replicas = 3))).database.get
    assertEquals(own.replicasAsked, Some(3))
    assertEquals(own.instances, 2)
    assertEquals(status(own = false).database.get.replicasAsked, Some(1), "the installation's")
  }

  test("a managed project is backed up with no backup target, and is not told it lacks one") {
    val backups = status(own = false).status.get
    assertEquals(backups.target, "none")
    assertEquals(backups.detail, None)
    assertEquals(backups.lines.map(_.phase), List("BackingUp"))
  }

  test("a host that failed is on the project's status, in the cloud provider's words") {
    val refused  = CloudResourceStatus(Some(1L), "Failed", detail = Some("no class 'colossal'"))
    val database = status(own = true, provisioned = false, host = Some(refused)).database.get
    assertEquals(database.detail, Some("no class 'colossal'"))
  }

  test(
    "a project in a location of its own says it needs a host of its own, once it has a service"
  ) {
    val waiting = status(own = false, provisioned = false, location = Some("frankfurt"))
    assertEquals(waiting.database.get.detail, Some(ManagedDatabases.NeedsOwnHost))
    assertEquals(waiting.status.get.lines, Nil)
    assertEquals(
      status(
        own = false,
        provisioned = false,
        location = Some("frankfurt"),
        services = 0
      ).database.get.detail,
      None,
      "a location may be set first, and the host after it"
    )
  }
