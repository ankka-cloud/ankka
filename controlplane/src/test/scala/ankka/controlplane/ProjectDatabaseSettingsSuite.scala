package ankka.controlplane

import com.github.plokhotnyuk.jsoniter_scala.core.readFromString
import ankka.controlplane.api.{DatabaseSetting, Installation, ProjectStatus}
import ankka.controlplane.api.Wire.given
import ankka.crd.AnkkaProjectStatus

/**
 * What a project may ask of its database (feature 071, contracts/control-plane.md): one case per
 * row of the refusal table, in its order, over real HTTP. A row is asked with everything after it
 * wrong too where it can be, so the order is what is tested and not only the words.
 */
class ProjectDatabaseSettingsSuite extends ManagedDatabaseRoutes:

  private val own = """{"host":"own","hostClass":"large"}"""

  override def beforeEach(context: BeforeEach): Unit =
    databases = Managed
    backups = BackupConfig.default
    reported.clear()

  private def put(token: String, body: String, project: String = "shop") =
    send("PUT", s"/projects/$project/database", token, Some(body))

  private def asked(project: String = "shop"): DatabaseSetting =
    val (code, body) = send("GET", s"/projects/$project/database", alice)
    assertEquals(code, 200, body)
    readFromString[DatabaseSetting](body)

  test(
    "a host of a project's own is refused on an installation with no cloud provider, naming the one needed"
  ) {
    databases = DatabaseConfig(ownHosts = false)
    for who <- Vector(alice, bob) do
      refused(
        put(who, own),
        409,
        "a database host of its own needs the cloud provider gcp, and the installation has none"
      )
  }

  test("a host of a project's own is refused where project databases are made in the cluster") {
    databases = DatabaseConfig(managed = false, ownHosts = false, cloud = true)
    for who <- Vector(alice, bob) do refused(put(who, own), 409, "managed database backend")
  }

  test("a host of a project's own is refused where the installation allows only the shared one") {
    databases = Managed.copy(ownHosts = false)
    for who <- Vector(alice, bob) do
      refused(put(who, own), 403, "allows only the shared database host")
  }

  test("a member who is not an owner may ask for nothing that is billed") {
    for body <- Vector(
        own,
        """{"host":"own"}""",
        """{"host":"own","replicas":1}""",
        """{"host":"own","retentionDays":90}""",
        """{"host":"own","replicas":1,"synchronous":true}""",
        """{"replicas":1}""",
        """{"retentionDays":90}"""
      )
    do refused(put(bob, body), 403, "only an owner of the organization")
  }

  test("a member of a project in the cluster asks for replicas, as before") {
    databases = DatabaseConfig.default
    makeProject("cluster")
    assertEquals(put(bob, """{"replicas":1,"retentionDays":90}""", "cluster")._1, 200)
    assertEquals(asked("cluster").replicas, 1)
  }

  test("an owner asks for a host of the project's own and its class before its first database") {
    makeProject("bank")
    val (code, body) = put(
      alice,
      """{"host":"own","hostClass":"large","replicas":1,"retentionDays":90,"rehearse":"weekly"}""",
      "bank"
    )
    assertEquals(code, 200, body)
    val setting = asked("bank")
    assertEquals(setting.host -> setting.hostClass, Some("own") -> Some("large"))
    assertEquals(setting.retentionDays, Some(90))
    assertEquals(setting.backend -> setting.hostInUse, None -> None, "it has no database yet")
    // And may think again, until it has one.
    assertEquals(put(alice, """{"host":"own","hostClass":"small"}""", "bank")._1, 200)
    assertEquals(put(alice, """{"host":"shared"}""", "bank")._1, 200)
  }

  test("a project with a database cannot be moved, from or to either host, nor to another class") {
    makeProject("moved")
    assertEquals(put(alice, own, "moved")._1, 200)
    reported("moved") = onHost("own", "ledger")
    for body <- Vector("""{"host":"shared"}""", """{"host":"own","hostClass":"small"}""") do
      refused(put(alice, body, "moved"), 409, "a project database cannot be moved")
    reported("shop") = onHost("shared", "cart")
    refused(put(alice, own), 409, "a project database cannot be moved")
    // One made in the cluster, on an installation that has since turned to managed.
    reported("shop") = AnkkaProjectStatus(database = database("cluster", None))
    refused(put(alice, own), 409, "a project database cannot be moved")
  }

  test("a setting that names no host leaves a project with a database on the one it has") {
    // As a client older than hosts sends it: the setting is whole, and this is not asking to move.
    makeProject("kept")
    assertEquals(put(alice, own, "kept")._1, 200)
    reported("kept") = onHost("own", "ledger")
    val (code, body) = put(alice, """{"replicas":1}""", "kept")
    assertEquals(code, 200, body)
    val setting = asked("kept")
    assertEquals(setting.host -> setting.hostClass, Some("own") -> Some("large"))
    assertEquals(setting.replicas, 1)
    assertEquals(put(bob, """{"replicas":1,"rehearse":"daily"}""", "kept")._1, 200)
  }

  test("a project on a host of its own asks for replicas and a longer window, with its database") {
    makeProject("grown")
    assertEquals(put(alice, own, "grown")._1, 200)
    reported("grown") = onHost("own", "ledger")
    val more = """{"host":"own","hostClass":"large","replicas":2,"retentionDays":90}"""
    refused(put(bob, more, "grown"), 403, "only an owner")
    assertEquals(put(alice, more, "grown")._1, 200)
    // A member may still say how often it is rehearsed, which changes nothing that is billed.
    assertEquals(
      put(bob, more.replace("}", ""","rehearse":"daily"}"""), "grown")._1,
      200
    )
    // Nor is the project told to ask again for what it has when the installation thinks again.
    databases = Managed.copy(ownHosts = false)
    assertEquals(put(alice, more, "grown")._1, 200)
  }

  test("a project on the shared host asks for no replicas, window or rehearsal of its own") {
    for status <- Vector(None, Some(onHost("shared", "cart"))) do
      reported.clear()
      status.foreach(reported("shop") = _)
      refused(put(alice, """{"replicas":1}"""), 409, "runs the replicas the installation asks for")
      refused(
        put(alice, """{"retentionDays":90}"""),
        409,
        "keeps the retention window of the installation"
      )
      refused(
        put(alice, """{"rehearse":"weekly"}"""),
        409,
        "restores itself only on a database host of its own"
      )
  }

  test("a project names a location where its database host would be made, and not otherwise") {
    // This installation keeps its buckets in Garage, which has none to choose.
    def locate() =
      send("PUT", "/projects/shop/location", alice, Some("""{"location":"frankfurt"}"""))
    try assertEquals(locate()._1, 204)
    finally send("DELETE", "/projects/shop/location", alice): Unit
    databases = DatabaseConfig(managed = false, ownHosts = false, cloud = true)
    refused(locate(), 409, "no location to choose")
  }

  test("a setting that is no setting is refused before who asked it") {
    refused(put(bob, """{"host":"elsewhere"}"""), 400, "shared or own")
    refused(put(bob, """{"hostClass":"large"}"""), 400, "a class is asked of a database host")
    refused(put(bob, """{"host":"own","retentionDays":7}"""), 400, "at least 30 days")
  }

  test("a project's setting says where its database is, and no one sets that") {
    reported("shop") = onHost("shared", "cart")
    assertEquals(asked().backend -> asked().hostInUse, Some("managed") -> Some("shared"))
    val (code, body) = put(alice, """{"backend":"cluster","hostInUse":"own"}""")
    assertEquals(code, 200, body)
    assertEquals(asked().backend -> asked().hostInUse, Some("managed") -> Some("shared"))
    reported.clear()
    assertEquals(asked().backend -> asked().hostInUse, None -> None)
  }

  test(
    "a member who is not an owner rehearses a managed project database once a day, and an owner as they ask"
  ) {
    // Each is a billed database host, which a member may not ask for.
    reported("shop") = onHost("own", "cart")
    def rehearse(token: String) = send("POST", "/projects/shop/rehearsals", token, Some("{}"))
    def ended(body: String)     =
      val made = readFromString[ankka.controlplane.api.RehearsalView](body)
      testKit.componentClient
        .forEventSourcedEntity(ankka.core.EntityId("shop"))
        .call(ankka.controlplane.application.ProjectEntity.observeRehearsal)
        .invoke(
          ankka.controlplane.domain.ObserveRehearsal(
            made.name,
            made.line,
            java.time.Instant.parse(Last),
            "Completed",
            Some(60L)
          )
        ): Unit
    val (code, body) = rehearse(bob)
    assertEquals(code, 200, body)
    ended(body)
    val at = readFromString[ankka.controlplane.api.RehearsalView](body).requestedAt.get
    refused(rehearse(bob), 409, "one a day")
    refused(rehearse(bob), 409, at.plus(java.time.Duration.ofHours(24)).toString)
    // Names are by the minute, so an owner's straight after is refused for its name at the worst.
    val (again, said) = rehearse(alice)
    assert(again == 200 || !said.contains("one a day"), said)
    if again == 200 then ended(said)
    // A project in the cluster costs nothing more to rehearse.
    reported("shop") =
      AnkkaProjectStatus(backups = onHost("own").backups, database = database("cluster", None))
    backups = BackupConfig(target = "object-store")
    assert(!rehearse(bob)._2.contains("one a day"))
  }

  test("a class is a word or two of a cloud's, and the setting it is kept in is for ever") {
    for bad <- Vector("", "x" * 64, "large; drop", "-large") do
      refused(put(alice, s"""{"host":"own","hostClass":"$bad"}"""), 400, "a class is 1 to 63")
  }

  // ── What is read of it ────────────────────────────────────────────────────

  private def status(project: String = "shop"): ProjectStatus =
    readFromString[ProjectStatus](send("GET", s"/projects/$project/status", alice)._2)

  test("a managed project is backed up on an installation with no backup target") {
    reported("shop") = onHost("shared", "cart")
    val read = status()
    assert(read.backedUp, read.toString)
    assertEquals(read.detail, None)
    assertEquals(read.database.flatMap(_.backend), Some("managed"))
    assertEquals(read.database.flatMap(_.host), Some("shared"))
    reported("shop") = reported("shop").copy(backups =
      reported("shop").backups.map(b =>
        b.copy(lines =
          b.lines.map(_.copy(phase = "Failing", failing = Some("the archive is full")))
        )
      )
    )
    val failing = status()
    assert(!failing.backedUp)
    assertEquals(failing.lines.head.failing, Some("the archive is full"))
  }

  test("why a project's database host is not there is said word for word") {
    reported("shop") = AnkkaProjectStatus(database =
      Some(
        ankka.crd.ProjectDatabaseStatus("ankka-db", detail = Some("no class 'colossal'"))
      )
    )
    assertEquals(status().detail, Some("no class 'colossal'"))
    assert(!status().backedUp)
  }

  test("a managed installation never says that a project with no database is not backed up") {
    reported("shop") = AnkkaProjectStatus()
    assertEquals(status().detail, Some("the project has no database yet"))
    val read = readFromString[Installation](send("GET", "/installation", bob)._2)
    assertEquals(read.database.map(_.backend), Some("managed"))
    assertEquals(read.database.map(_.ownHosts), Some(true))
    assert(
      read.backups.flatMap(_.notBackedUp).exists(_.contains("backed up by the cloud")),
      read.backups.toString
    )
    databases = DatabaseConfig.default
    assertEquals(status().detail, Some(ankka.controlplane.api.BackupPhrases.NoTarget))
  }
