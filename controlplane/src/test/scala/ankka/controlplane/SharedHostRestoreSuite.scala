package ankka.controlplane

import com.github.plokhotnyuk.jsoniter_scala.core.readFromString
import ankka.controlplane.api.{SharedRestoreView, SharedSwitched}
import ankka.controlplane.api.Wire.given
import ankka.controlplane.application.{ProjectEntity, ServiceEntity}
import ankka.controlplane.deploy.ProjectProjection
import ankka.controlplane.domain.ServiceKey
import ankka.core.EntityId

/**
 * The shared database host's restore (feature 071, research R20), over real HTTP: asked once by a
 * platform administrator, carried by every project on the host and by no other, and switched
 * together.
 */
class SharedHostRestoreSuite extends ManagedDatabaseRoutes:

  private val Inside = "2026-12-10T00:00:00Z"

  override def beforeAll(): Unit =
    super.beforeAll()
    for project <- Vector("games", "bank") do makeProject(project)
    for (project, service) <- Vector("shop" -> "cart", "games" -> "lobby", "bank" -> "ledger") do
      deploy(project, service)
      observe(project, service, "Provisioned", managed = true)
    reported("shop") = onHost("shared", "cart")
    reported("games") = onHost("shared", "lobby")
    reported("bank") = onHost("own", "ledger")
    waitUntil("every project is listed") {
      Vector("shop", "games", "bank").forall(p =>
        send("GET", "/projects", alice)._2.contains(s""""id":"$p"""")
      )
    }

  private def restore(token: String, moment: String = Inside) =
    send("POST", "/installation/database/restores", token, Some(s"""{"targetTime":"$moment"}"""))
  private def switch(token: String, to: String) =
    send("POST", "/installation/database/switch", token, Some(s"""{"to":"$to"}"""))

  private def restoresOf(project: String) =
    testKit.componentClient
      .forEventSourcedEntity(EntityId(project))
      .call(ProjectEntity.restores)
      .invoke()

  private def clusterOf(project: String, service: String): Option[String] =
    testKit.componentClient
      .forEventSourcedEntity(EntityId(ServiceKey(project, service).id))
      .call(ServiceEntity.desiredState)
      .invoke()
      .flatMap(_.databaseCluster)

  private var name: String = ""

  test("nobody but a platform administrator restores, reads or switches the shared host") {
    for who <- Vector(alice, bob) do
      refused(restore(who), 403, "platform administrator")
      refused(switch(who, "shared"), 403, "platform administrator")
      refused(send("GET", "/installation/database/restores", who), 403, "platform administrator")
  }

  test("a moment outside the reported window is refused with the moments that can be reached") {
    val answer = restore(root, "2026-01-01T00:00:00Z")
    assertEquals(answer._1, 400, answer._2)
    assert(answer._2.contains(First) && answer._2.contains(Last), answer._2)
  }

  test("a restore is carried by every project on the shared host, and by no other") {
    val (code, body) = restore(root)
    assertEquals(code, 200, body)
    val view = readFromString[SharedRestoreView](body)
    name = view.name
    assertEquals(view.phase, "Restoring")
    assertEquals(view.projects.map(_.project).sorted, Vector("games", "shop"))
    for project <- Vector("shop", "games") do
      val recorded = restoresOf(project)(name)
      assert(recorded.shared, project)
      assertEquals(
        ProjectProjection
          .spec(project, Map.empty, restores = restoresOf(project))
          .restores
          .map(r => r.name -> r.shared),
        List(name -> true)
      )
    assertEquals(restoresOf("bank"), Map.empty)
  }

  test("a second restore is refused while one is in progress, and a switch to it too") {
    refused(restore(root), 409, "in progress")
    refused(switch(root, name), 409, "only a verified restore")
    refused(switch(root, "ankka-db-r000000000000"), 400, "is not a restore")
  }

  test("a checked restore says what each project's services hold") {
    reported("shop") = reported("shop").copy(restores = List(checked(name, "cart")))
    val part =
      readFromString[SharedRestoreView](
        send("GET", s"/installation/database/restores/$name", root)._2
      )
    assertEquals(part.phase, "Restoring", "until every project's is checked")
    reported("games") = reported("games").copy(restores = List(checked(name, "lobby")))
    val view =
      readFromString[SharedRestoreView](
        send("GET", s"/installation/database/restores/$name", root)._2
      )
    assertEquals(view.phase, "Verified")
    assertEquals(view.reachedAt.map(_.toString), Some(Inside))
    for project <- view.projects do
      assert(project.services.forall(s => s.present && s.journalRows > 0), project.toString)
    assertEquals(send("GET", "/installation/database/restores/nothing", root)._1, 404)
  }

  test("a project whose status cannot be read stops a restore and a switch, and is not left out") {
    unreadable = Set("games")
    try
      for (code, body) <- Vector(restore(root), switch(root, name), switch(root, "shared")) do
        assertEquals(code, 503, body)
        assert(body.contains("games"), body)
      assertEquals(clusterOf("shop", "cart"), None, "nothing was moved")
      refused(
        send("PUT", "/projects/games/database", alice, Some("""{"host":"own"}""")),
        503,
        "where its database is"
      )
    finally unreadable = Set.empty
  }

  test("a status that cannot be read a second time is not read a second time") {
    // A read that failed after the first write would leave a switch half done and say it was not.
    readOnce = true
    try
      val (code, body) = switch(root, name)
      assertEquals(code, 200, body)
      assertEquals(readFromString[SharedSwitched](body).switched.sorted, Vector("games", "shop"))
    finally
      readOnce = false
      switch(root, "shared"): Unit
  }

  test("one project's failed check is its own: the others are switched, and it is said to stay") {
    val was = reported("games")
    reported("games") = was.copy(restores =
      List(checked(name, "lobby").copy(phase = "Failed", detail = Some("too many databases")))
    )
    try
      val view = readFromString[SharedRestoreView](
        send("GET", s"/installation/database/restores/$name", root)._2
      )
      assertEquals(view.phase, "Verified")
      assertEquals(view.projects.find(_.project == "games").map(_.phase), Some("Failed"))
      val outcome = readFromString[SharedSwitched](switch(root, name)._2)
      assertEquals(outcome.switched, Vector("shop"))
      assertEquals(outcome.notSwitched.map(_.project), Vector("games"))
      assert(outcome.notSwitched.head.why.contains("too many databases"), outcome.toString)
      assertEquals(clusterOf("games", "lobby"), None)
    finally
      switch(root, "shared"): Unit
      reported("games") = was
  }

  test("a switch moves every project on the shared host that the moment had, and says which not") {
    // Made after the restore was asked for, and so in neither the record nor the copy.
    makeProject("late")
    deploy("late", "newcomer")
    reported("late") = onHost("shared", "newcomer")
    waitUntil("the late project is listed")(
      send("GET", "/projects", alice)._2.contains(""""id":"late"""")
    )
    val (code, body) = switch(root, name)
    assertEquals(code, 200, body)
    val outcome = readFromString[SharedSwitched](body)
    assertEquals(outcome.switched.sorted, Vector("games", "shop"))
    assertEquals(outcome.notSwitched.map(_.project), Vector("late"))
    assert(outcome.notSwitched.head.why.contains("after the restore"), body)
    assertEquals(clusterOf("shop", "cart"), Some(name))
    assertEquals(clusterOf("games", "lobby"), Some(name))
    assertEquals(clusterOf("bank", "ledger"), None)
    assertEquals(clusterOf("late", "newcomer"), None)
  }

  test(
    "who switched, when, and from and to where is on the installation, each project and each service"
  ) {
    val view = readFromString[SharedRestoreView](
      send("GET", s"/installation/database/restores/$name", root)._2
    )
    // Switched and back by the two tests before, and then once more.
    val there = "ankka-db" -> name
    assertEquals(
      view.switches.map(s => s.from -> s.to),
      Vector(there, there.swap, there, there.swap, there)
    )
    assert(view.switches.forall(s => s.by.isDefined && s.at.isDefined), view.switches.toString)
    for (project, service) <- Vector("shop" -> "cart", "games" -> "lobby") do
      val (_, history) = send("GET", s"/services/$project/$service/history", alice)
      assert(history.contains("switched") && history.contains(name), history)
      val (_, project2) = send("GET", s"/projects/$project/history", alice)
      assert(project2.contains("restore-requested") && project2.contains(name), project2)
      assert(project2.contains("database-switched"), project2)
      assert(project2.contains(s"from ankka-db to $name"), project2)
  }

  test("the projects are switched back as they were switched") {
    val (code, body) = switch(root, "shared")
    assertEquals(code, 200, body)
    assertEquals(clusterOf("shop", "cart"), None)
    assertEquals(clusterOf("games", "lobby"), None)
    val view = readFromString[SharedRestoreView](
      send("GET", s"/installation/database/restores/$name", root)._2
    )
    assertEquals(
      view.switches.map(s => s.from -> s.to),
      Vector.fill(3)(Vector("ankka-db" -> name, name -> "ankka-db")).flatten
    )
  }
