package ankka.operator

import ankka.crd.{
  AnkkaProject,
  AnkkaProjectSpec,
  AnkkaProjectStatus,
  AnkkaService,
  AnkkaServiceSpec,
  CloudResource,
  CloudResourceStatus,
  ProjectDatabaseSpec,
  RehearsalEntry,
  RehearsalStatus,
  RestoreEntry,
  RestoreStatus
}

import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.Base64
import java.util.zip.GZIPOutputStream
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*

/**
 * Restores and rehearsals of a managed project database (feature 071, research R10, R12 and R20),
 * each case one pass over a world that is a map.
 */
class ManagedRecoverySuite extends munit.FunSuite:

  private def named(project: String, service: String) = ankka.crd.Databases.name(project, service)

  private val now      = Instant.parse("2026-12-19T12:00:00Z")
  private val line     = "ankka-db-r202612191155"
  private val moment   = "2026-12-19T11:50:00Z"
  private val cloud    = CloudSettings("gcp", "acct", "london", None, 2.minutes, 1.hour)
  private val settings = Settings.default.copy(
    cloud = Some(cloud),
    databases = ManagedDatabaseSettings(DatabaseBackend.Managed, "medium", 1, false, true)
  )

  private def outputs(id: String, more: (String, String)*) = Map(
    "hostId"       -> id,
    "host"         -> s"$id.example",
    "port"         -> "5432",
    "authority"    -> "PEM",
    "verification" -> "verify-full"
  ) ++ more

  private def ready(outputs: Map[String, String] = Map.empty) =
    CloudResourceStatus(Some(1L), "Ready", outputs = outputs, credentialGeneration = Some(1L))

  private val live   = ("ankka-bank", "bank.database-host")         -> ready(outputs("h-1"))
  private val shared = ("ankka-operator", "platform.database-host") -> ready(outputs("h-shared"))
  private val made = ("ankka-bank", "bank.database-host-r202612191155") ->
    ready(outputs("h-2", "reachedMoment" -> moment))
  private val login = ("ankka-bank", s"bank.database-verify-$line") -> ready()

  private def service(name: String, project: String = "bank") =
    val s = AnkkaService(s"ankka-$project", name, AnkkaServiceSpec(project, name, image = "i"))
    s.getMetadata.setUid(s"$name-uid")
    s

  private def project(
      id: String,
      restores: List[RestoreEntry] = Nil,
      database: Option[ProjectDatabaseSpec] = Some(
        ProjectDatabaseSpec(replicas = 1, host = Some("own"), hostClass = Some("large"))
      )
  ) =
    val p = AnkkaProject(
      s"ankka-$id",
      id,
      AnkkaProjectSpec(projectId = id, database = database, restores = restores)
    )
    p.getMetadata.setUid(s"$id-uid")
    p

  private val entry = RestoreEntry(line, "ankka-db", moment, "2026-12-19T11:55:00Z")

  private def world(
      requests: Map[(String, String), CloudResourceStatus],
      job: JobState = JobState.Absent,
      of: AnkkaProject = project("bank", List(entry)),
      own: Boolean = true,
      services: Vector[AnkkaService] = Vector(service("wallet"), service("rewards")),
      specs: Map[String, Map[String, String]] = Map.empty,
      at: Instant = now
  ) =
    ManagedRecovery.World(
      of,
      settings,
      cloud,
      own,
      services,
      (ns, name) =>
        requests
          .get(ns -> name)
          .map(s =>
            CloudObservation(
              1L,
              now,
              Some(s),
              specs.get(name).map(p => ankka.crd.CloudResourceSpec("gcp", parameters = p))
            )
          ),
      (_, _) => job,
      at
    )

  private def requested(actions: Vector[Action]): Map[String, CloudResource] =
    actions.collect { case Action.EnsureCloudResource(r) => r.getMetadata.getName -> r }.toMap

  /** What the Job leaves: the report compressed, as `DatabaseQueries.Report.script` writes it. */
  private def report(rows: String*): JobState =
    val bytes = ByteArrayOutputStream()
    val gzip  = GZIPOutputStream(bytes)
    gzip.write(rows.map(_ + "\n").mkString.getBytes("UTF-8"))
    gzip.close()
    JobState.Succeeded(Base64.getEncoder.encodeToString(bytes.toByteArray))

  private val read = report(s"${named("bank", "wallet")}|12|1|2|3|4|9|stripe,other")

  // ── A restore ─────────────────────────────────────────────────────────────

  test("a restore asks for a host beside the project's, made from it at the moment") {
    val pass = ManagedRecovery.restores(world(Map(live)), None)
    val host = requested(pass.actions)
    assertEquals(host.keySet, Set("bank.database-host-r202612191155"))
    val p = host.values.head.getSpec.parameters
    assertEquals(p("purpose"), "restore")
    assertEquals(p("fromHost"), "h-1")
    assertEquals(p("moment"), moment)
    assertEquals(p("class") -> p("replicas"), "large" -> "1", "as the project's own")
    assertEquals(pass.statuses.map(_.phase), List("Restoring"))
    assert(pass.inProgress)
  }

  test("a restore is made where its project's host is and of its class, whatever is asked since") {
    val parameters = Map("class" -> "small", "location" -> "paris")
    val pass       = ManagedRecovery.restores(
      world(Map(live), specs = Map("bank.database-host" -> parameters)),
      None
    )
    val p = requested(pass.actions).values.head.getSpec.parameters
    assertEquals(p("class") -> p("location"), "small" -> "paris")
  }

  test("a restore whose project's host is not known yet asks for nothing") {
    val pass = ManagedRecovery.restores(world(Map.empty), None)
    assertEquals(pass.actions, Vector.empty)
    assertEquals(pass.statuses.map(_.phase), List("Restoring"))
  }

  test("a restore the cloud provider refuses has failed, in its words") {
    val refused =
      CloudResourceStatus(Some(1L), "Failed", detail = Some("cannot be reached: a to b"))
    val pass = ManagedRecovery.restores(
      world(Map(live, "ankka-bank" -> "bank.database-host-r202612191155" -> refused)),
      None
    )
    assertEquals(
      pass.statuses.map(s => s.phase -> s.detail),
      List("Failed" -> Some("cannot be reached: a to b"))
    )
  }

  test("a made restore is read with a login that only reads, ends in an hour, and is asked once") {
    val pass  = ManagedRecovery.restores(world(Map(live, made)), None)
    val asked = requested(pass.actions)(s"bank.database-verify-$line")
    assertEquals(
      asked.getSpec.parameters,
      Map(
        "host"       -> "h-2",
        "database"   -> Vector("rewards", "wallet").map(named("bank", _)).mkString(","),
        "access"     -> "read",
        "secretName" -> "platform.verify-db-login-r202612191155",
        "expiresAt"  -> "2026-12-19T13:00:00Z"
      )
    )
    assertEquals(
      asked.getMetadata.getOwnerReferences.asScala.map(_.getKind).toVector,
      Vector("AnkkaProject")
    )
    // Ten minutes on, the same request says the same hour.
    val later = ManagedRecovery.restores(
      world(
        Map(live, made, login),
        at = now.plusSeconds(600),
        specs = Map(s"bank.database-verify-$line" -> asked.getSpec.parameters)
      ),
      None
    )
    assertEquals(
      requested(later.actions)(s"bank.database-verify-$line").getSpec.parameters("expiresAt"),
      "2026-12-19T13:00:00Z"
    )
  }

  test("the Job that reads it checks the host's certificate, holds no value and ends itself") {
    val pass = ManagedRecovery.restores(world(Map(live, made, login)), None)
    val job  = pass.actions.collectFirst { case Action.EnsureVerifyJob(j) => j }.get
    assertEquals(job.getMetadata.getName, s"ankka-db-verify-$line")
    assertEquals(job.getSpec.getTtlSecondsAfterFinished.intValue, 3600)
    val pod       = job.getSpec.getTemplate.getSpec
    val container = pod.getContainers.get(0)
    val env       = container.getEnv.asScala.map(e => e.getName -> e.getValue).toMap
    assertEquals(env("PGHOST"), "h-2.example")
    assertEquals(env("PGSSLMODE"), "verify-full")
    assertEquals(env("DATABASES"), Vector("rewards", "wallet").map(named("bank", _)).mkString(" "))
    assertEquals(
      container.getEnvFrom.asScala.map(_.getSecretRef.getName).toVector,
      Vector("platform.verify-db-login-r202612191155")
    )
    assertEquals(pod.getAutomountServiceAccountToken, java.lang.Boolean.FALSE)
    assertEquals(pod.getVolumes.get(0).getConfigMap.getName, s"ankka-db-authority-$line")
    assert(!requested(pass.actions).keys.exists(_.startsWith("wallet-database")), "not checked yet")
  }

  test("a checked restore says what each service's database holds, and which was not there") {
    val pass = ManagedRecovery.restores(world(Map(live, made, login), read), None)
    val done = pass.statuses.head
    assertEquals(done.phase, "Verified")
    assertEquals(done.reachedAt, Some(moment))
    val wallet = done.services.find(_.name == "wallet").get
    assertEquals(
      (wallet.present, wallet.journalRows, wallet.stateRows, wallet.offsetRows, wallet.timerRows),
      (true, 12L, 1L, 5L, 4L)
    )
    assertEquals(wallet.highestSequence, 9L)
    assertEquals(wallet.changedSecrets, List("stripe", "other"))
    assertEquals(done.services.find(_.name == "rewards").map(_.present), Some(false))
    assert(!pass.inProgress)
  }

  test("a checked restore's databases are asked for, and not one the moment had none of") {
    val pass  = ManagedRecovery.restores(world(Map(live, made, login), read), None)
    val asked = requested(pass.actions)
    assertEquals(
      asked("wallet-database-r202612191155").getSpec.parameters,
      Map("host" -> "h-2", "name" -> named("bank", "wallet"))
    )
    assert(!asked.contains("rewards-database-r202612191155"))
    // Kept afterwards, when the Job is gone and nothing is read again.
    val after = ManagedRecovery.restores(
      world(Map(live, made)),
      Some(AnkkaProjectStatus(restores = pass.statuses))
    )
    assertEquals(after.statuses, pass.statuses)
    assertEquals(requested(after.actions).keySet, Set("wallet-database-r202612191155"))
  }

  test("a restore that could not be read has failed, with what the Job left") {
    val pass = ManagedRecovery.restores(
      world(Map(live, made, login), JobState.Failed("permission denied")),
      None
    )
    assertEquals(pass.statuses.map(_.phase), List("Failed"))
    assert(pass.statuses.head.detail.exists(_.contains("permission denied")))
    val garbled = ManagedRecovery.restores(
      world(Map(live, made, login), JobState.Succeeded("not a report")),
      None
    )
    assertEquals(garbled.statuses.map(_.phase), List("Failed"), "never read as holding nothing")
  }

  test("a restore a service is switched to is in use") {
    val switched = service("wallet")
    switched.setSpec(switched.getSpec.copy(databaseCluster = Some(line)))
    val kept = RestoreStatus(line, "ankka-db", moment, "Verified")
    val pass = ManagedRecovery.restores(
      world(Map(live, made), services = Vector(switched)),
      Some(AnkkaProjectStatus(restores = List(kept)))
    )
    assertEquals(pass.statuses.map(_.phase), List("InUse"))
  }

  test("a restore in use is asked what the project's host would be, and the status is of it") {
    val bigger = ProjectDatabaseSpec(
      replicas = 2,
      host = Some("own"),
      hostClass = Some("large"),
      retentionDays = Some(90)
    )
    def on(name: String) =
      val s = service(name)
      s.setSpec(s.getSpec.copy(databaseCluster = Some(line)))
      s
    val running = made._1 -> ready(
      outputs("h-2", "instances" -> "3", "readyInstances" -> "3")
    )
    val begun = world(
      Map(live, running),
      of = project("bank", List(entry), Some(bigger)),
      services = Vector(on("wallet"), on("rewards")),
      specs = Map(
        made._1._2           -> Map("fromHost" -> "h-1", "moment" -> moment),
        "bank.database-host" -> Map("class" -> "small", "location" -> "paris")
      )
    )
    val was = Some(
      AnkkaProjectStatus(restores = List(RestoreStatus(line, "ankka-db", moment, "Verified")))
    )
    val pass  = ProjectReconciler.managed(begun, provisioned = true, was)
    val asked = requested(pass.actions)(made._1._2).getSpec.parameters
    assertEquals(asked("replicas") -> asked("retentionDays"), "2" -> "90")
    assertEquals(asked("fromHost") -> asked("moment"), "h-1"     -> moment, "made from what it was")
    assertEquals(asked("class")    -> asked("location"), "small" -> "paris")
    assertEquals(pass.backups.restores.map(_.phase), List("InUse"))
    assertEquals(
      pass.backups.database.map(d => (d.cluster, d.instances, d.readyInstances)),
      Some((line, 3, 3))
    )
    // One nobody is on is left as it was made.
    val idle = ManagedRecovery.restores(
      world(Map(live, running), specs = Map(made._1._2 -> Map("fromHost" -> "h-1"))),
      was
    )
    assert(!requested(idle.actions).contains(made._1._2), idle.actions.toString)
  }

  test("a project whose installation names no provider keeps its report, and nothing is asked") {
    val was = AnkkaProjectStatus(
      restores = List(RestoreStatus(line, "ankka-db", moment, "Restoring"))
    )
    val pass = ProjectReconciler.withoutProvider(
      ProjectReconciler.managed(world(Map(live)), provisioned = true, Some(was)),
      Some(was)
    )
    assertEquals(pass.actions, Vector.empty[Action])
    assertEquals(pass.backups.database.flatMap(_.backend), Some("managed"))
    assertEquals(pass.backups.database.flatMap(_.detail), Some(ManagedDatabases.NoProvider))
    assertEquals(pass.backups.restores, was.restores)
  }

  test("a project on the shared host asks for no restore of its own") {
    val pass = ManagedRecovery.restores(world(Map(shared), own = false), None)
    assertEquals(pass.actions, Vector.empty)
    assertEquals(
      pass.statuses.map(s => s.phase -> s.detail),
      List("Failed" -> Some(ManagedRecovery.OnTheSharedHost))
    )
  }

  // ── The shared host's restore (R20) ───────────────────────────────────────

  private val sharedEntry = entry.copy(shared = true)
  private val sharedMade  =
    ("ankka-operator", "platform.database-host-r202612191155") -> ready(outputs("h-s2"))

  private def onShared(
      id: String,
      requests: Map[(String, String), CloudResourceStatus],
      job: JobState = JobState.Absent
  ) =
    ManagedRecovery.restores(
      world(
        requests,
        job,
        of = project(id, List(sharedEntry), database = None),
        own = false,
        services = Vector(service("cart", id))
      ),
      None
    )

  test("two projects' passes ask for one host for a restore of the shared one") {
    val shop  = requested(onShared("shop", Map(shared)).actions)
    val games = requested(onShared("games", Map(shared)).actions)
    assertEquals(shop.keySet, Set("platform.database-host-r202612191155"))
    assertEquals(shop.keySet, games.keySet)
    assertEquals(shop.values.head.getSpec, games.values.head.getSpec)
    val asked = shop.values.head
    assertEquals(asked.getMetadata.getNamespace, "ankka-operator")
    assertEquals(asked.getMetadata.getOwnerReferences.asScala.toVector, Vector.empty)
    assertEquals(asked.getSpec.parameters("fromHost"), "h-shared")
    assertEquals(asked.getSpec.parameters("class"), "medium", "the installation's")
  }

  test("each project on the shared host checks its own databases in the restore") {
    val pass  = onShared("shop", Map(shared, sharedMade))
    val asked = requested(pass.actions)(s"shop.database-verify-$line")
    assertEquals(asked.getSpec.parameters("host"), "h-s2")
    assertEquals(asked.getSpec.parameters("database"), named("shop", "cart"))
  }

  test("a project with a host of its own takes no part in a restore of the shared one") {
    val pass = ManagedRecovery.restores(
      world(Map(live, shared), of = project("bank", List(sharedEntry))),
      None
    )
    assertEquals(pass.actions, Vector.empty)
  }

  // ── A rehearsal ───────────────────────────────────────────────────────────

  private val rehearsal  = "ankka-db-x202612191155"
  private val asksFor    = RehearsalEntry(rehearsal, "ankka-db", moment, "2026-12-19T11:55:00Z")
  private val rehearsing = ("ankka-bank", "bank.database-host-x202612191155")
  private val reader     = ("ankka-bank-rehearsal", s"bank.database-verify-$rehearsal") -> ready()

  private def rehearse(
      requests: Map[(String, String), CloudResourceStatus],
      before: Option[RehearsalStatus] = None,
      job: JobState = JobState.Absent,
      at: Instant = now
  ) =
    ManagedRecovery.rehearsals(
      world(requests, job, of = project("bank"), at = at),
      List(asksFor),
      before.map(r => AnkkaProjectStatus(rehearsals = List(r)))
    )

  private def removes(pass: ManagedRecovery.Outcome[RehearsalStatus]): Option[String] =
    requested(pass.actions)
      .get("bank.database-host-x202612191155")
      .flatMap(_.getSpec.parameters.get("remove"))

  test("a rehearsal asks for a host that says when it ends, and is not asked to go yet") {
    val pass = rehearse(Map(live))
    val p    = requested(pass.actions)("bank.database-host-x202612191155").getSpec.parameters
    assertEquals(p("purpose"), "rehearsal")
    assertEquals(p("expiresAt"), "2026-12-20T11:55:00Z", "its asking plus the time to live")
    assertEquals(p("remove"), "false")
    assertEquals(p("replicas"), "0")
    assertEquals(pass.statuses.map(_.outcome), List("Running"))
  }

  test("a rehearsal is checked in the project's rehearsal namespace, by what nothing there owns") {
    val pass = rehearse(Map(live, rehearsing -> ready(outputs("h-3")), reader))
    val job  = pass.actions.collectFirst { case Action.EnsureVerifyJob(j) => j }.get
    assertEquals(job.getMetadata.getNamespace, "ankka-bank-rehearsal")
    assertEquals(job.getMetadata.getOwnerReferences.asScala.toVector, Vector.empty)
    val asked = requested(pass.actions)(s"bank.database-verify-$rehearsal")
    assertEquals(asked.getMetadata.getNamespace, "ankka-bank-rehearsal")
    assertEquals(asked.getMetadata.getOwnerReferences.asScala.toVector, Vector.empty)
  }

  test("a rehearsal's host is asked to go once its report is kept, and it ends when it has") {
    val up      = Map(live, rehearsing -> ready(outputs("h-3")), reader)
    val checked = rehearse(
      up,
      job = read,
      at = now.plusSeconds(90),
      before = Some(RehearsalStatus(rehearsal, moment, "Running", Some(now.toString)))
    )
    assertEquals(removes(checked), Some("false"), "the report is not on the status yet")
    val kept = checked.statuses.head
    assertEquals(kept.outcome -> kept.elapsedSeconds, "Running" -> Some(90L))
    assertEquals(kept.services.map(_.name), List("rewards", "wallet"))
    val asked = rehearse(up, Some(kept))
    assertEquals(removes(asked), Some("true"))
    assertEquals(asked.statuses.map(_.outcome), List("Running"))
    val gone = rehearse(
      Map(live, rehearsing -> CloudResourceStatus(Some(1L), "Removed")),
      Some(kept)
    )
    assertEquals(
      gone.statuses.map(s => s.outcome -> s.elapsedSeconds),
      List("Completed" -> Some(90L))
    )
    assert(!gone.inProgress)
    val after = rehearse(Map(live), Some(gone.statuses.head))
    assertEquals(after.actions, Vector.empty, "nothing more is asked of it")
  }

  test("a rehearsal that failed asks for its host to go") {
    val pass = rehearse(
      Map(live, rehearsing -> CloudResourceStatus(Some(1L), "Failed", detail = Some("quota")))
    )
    assertEquals(pass.statuses.map(s => s.outcome -> s.detail), List("Failed" -> Some("quota")))
    assertEquals(removes(pass), Some("true"))
  }

  test("a host the cloud provider will not remove is said not to be") {
    val kept = RehearsalStatus(rehearsal, moment, "Running", Some(now.toString), Some(90L))
    val pass = rehearse(
      Map(live, rehearsing -> CloudResourceStatus(Some(1L), "Failed", detail = Some("refused"))),
      Some(kept)
    )
    assertEquals(pass.statuses.map(_.outcome), List("NotRemoved"))
    assert(pass.statuses.head.detail.exists(_.contains("refused")))
  }

  test("a rehearsal due on the project's schedule is rendered as one a member asked for") {
    val scheduled = project(
      "bank",
      database = Some(ProjectDatabaseSpec(host = Some("own"), rehearsalSchedule = Some("daily")))
    )
    val facts = outputs(
      "h-1",
      "backups"        -> "on",
      "lastBaseBackup" -> "2026-12-19T02:00:00Z",
      "lastRestorable" -> "2026-12-19T11:59:00Z",
      "reportedAt"     -> now.toString
    )
    val pass = ProjectReconciler.managed(
      world(Map(live._1 -> ready(facts)), of = scheduled),
      provisioned = true,
      None
    )
    val asked = requested(pass.actions)("bank.database-host-x202612191200").getSpec.parameters
    assertEquals(asked("purpose") -> asked("moment"), "rehearsal" -> "2026-12-19T11:59:00Z")
    assertEquals(pass.again, Some(ProjectReconciler.RecoveryRecheck))
  }

  // ── The report (verify first 2) ───────────────────────────────────────────

  test("forty services' counts fit in what Kubernetes keeps of a termination message") {
    val rows = (1 to 40).map(n =>
      s"a_project_of_some_length_service_number_${n}_abcdefg|${n * 918273645L}|${n * 12345}|${n * 777}" +
        s"|${n * 31}|${n * 9}|${n * 918273644L}|stripe-live-$n,webhook-key-$n"
    )
    report(rows*) match
      case JobState.Succeeded(message) =>
        assert(message.length <= 4096, message.length.toString)
        assertEquals(DatabaseQueries.Report.parse(message).map(_.size), Some(40))
      case other => fail(other.toString)
  }
