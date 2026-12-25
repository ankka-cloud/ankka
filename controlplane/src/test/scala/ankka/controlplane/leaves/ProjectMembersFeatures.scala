package ankka.controlplane.leaves

import ankka.controlplane.api.*
import ankka.controlplane.api.Wire.given

/** `features/organizations/project-members.feature`, over the control plane in this JVM. */
class ProjectMembersFeatures
    extends ProjectMemberSteps("../features/organizations/project-members.feature"):

  /** The last thing the person asked, to be asked again of a project that never existed. */
  private var ask: String => (Int, String) = _ => (0, "")

  private def asks(project: String)(request: String => (Int, String)): Unit =
    ask = request
    answered = request(id(project))

  private def lists(who: String): String =
    if services.contains(who) then
      if token.isEmpty then takeToken(theLeave)
      world.under(token, "GET", "/projects")._2
    else cp.send("GET", "/projects", as = id(who))._2

  Given("the service {string} is deployed in {string} and the service {string} in {string}") {
    (one: String, in: String, other: String, otherIn: String) =>
      service(one, in, acts = false)
      service(other, otherIn, acts = false)
  }

  // ── inviting ──────────────────────────────────────────────────────────────

  Given("{string} has invited {string} into {string} as a member of the project {string}") {
    (_: String, email: String, org: String, project: String) =>
      val sent = invite(s"${id(email.takeWhile(_ != '@'))}@example.test", org, project)
      assertEquals(sent._1, 204, sent._2)
      // A project the organization does not have is refused as one that does not exist.
      assertEquals(invite("eve@example.test", org, "elsewhere")._1, 404)
  }
  When("{string}, whose verified email is {string}, lists the projects") { (_: String, _: String) =>
    () // Read below, until the listing has followed the invitation.
  }
  Then("{string} is shown the project {string}") { (who: String, project: String) =>
    cp.eventually(s"$project is listed for $who") {
      Option.when(lists(who).contains(s""""id":"${id(project)}""""))(())
    }
  }
  Then("{string} is shown nothing of {string}") { (who: String, project: String) =>
    assert(!lists(who).contains(id(project)), lists(who))
    val asked =
      if services.contains(who) then world.under(token, "GET", s"/projects/${id(project)}")
      else cp.send("GET", s"/projects/${id(project)}", as = id(who))
    assertEquals(asked._1, 404)
  }

  // ── in their projects, and in the others ──────────────────────────────────

  When("{string} asks for the service {string} of the project {string}") {
    (person: String, name: String, project: String) =>
      asks(project)(p => cp.send("GET", s"/services/$p/$name", as = id(person)))
  }
  When("{string} asks for the project {string}") { (person: String, project: String) =>
    remember("project", project)
    asks(project)(p => cp.send("GET", s"/projects/$p", as = id(person)))
  }
  When("{string} applies a descriptor for the service {string} in {string}") {
    (person: String, name: String, project: String) =>
      services += name -> project
      remember("project", project)
      asks(project)(p =>
        cp.send(
          "PUT",
          s"/services/$p/$name",
          Some(s"""{"name":"$name","service":{"image":"x:1"}}"""),
          as = id(person)
        )
      )
  }
  When("{string} pauses the service {string}") { (person: String, name: String) =>
    remember("project", projectOf(name))
    asks(projectOf(name))(p => cp.send("POST", s"/services/$p/$name/pause", as = id(person)))
  }
  When("{string} reads the history of the service {string}") { (person: String, name: String) =>
    asks(projectOf(name))(p => cp.send("GET", s"/services/$p/$name/history", as = id(person)))
  }
  Then("{string} is shown the service {string}") { (_: String, name: String) =>
    assertEquals(world.read[ServiceStatus](answered).name, name)
  }
  Then("{string} is shown the history of {string}") { (_: String, _: String) =>
    assert(world.read[Vector[HistoryEntry]](answered).nonEmpty)
  }
  private def report(name: String): ServiceStatus =
    world.read[ServiceStatus](
      cp.send("GET", s"/services/${id(projectOf(name))}/$name", as = ownerOfService(name))
    )
  Then("the service {string} is applied") { (name: String) =>
    assertEquals(answered._1, 200, answered._2)
    assertEquals(report(name).generation, 1L)
  }
  Then("the service {string} is paused")((name: String) => assert(report(name).paused))
  Then("the service {string} is not paused")((name: String) => assert(!report(name).paused))
  Then("{string} has no service {string}") { (project: String, name: String) =>
    val owner = ownerOf(organizationOfProject(project))
    assertEquals(cp.send("GET", s"/services/${id(project)}/$name", as = owner)._1, 404)
  }
  Then("{string} is given the same answer as for a project that never existed") { (_: String) =>
    sameAsNever(remembered("project"), ask("never-was"))
  }

  // ── above a project ───────────────────────────────────────────────────────

  /** Beyond what they may do, and not a body the route could not read or a thing not there. */
  private def refused(sent: (Int, String)): Unit =
    answered = sent
    assertEquals(sent._1, 403, sent._2)

  When("{string} lists the members of {string}") { (person: String, org: String) =>
    answered = cp.send("GET", s"/organizations/${id(org)}/members", as = id(person))
  }
  When("{string} invites {string} into {string}") { (person: String, email: String, org: String) =>
    refused(
      cp.send(
        "POST",
        s"/organizations/${id(org)}/members",
        Some(s"""{"email":"$email"}"""),
        as = id(person)
      )
    )
  }
  When("{string} lists the deploy tokens of {string}") { (person: String, org: String) =>
    refused(cp.send("GET", s"/organizations/${id(org)}/tokens", as = id(person)))
  }
  When("{string} renames {string}") { (person: String, org: String) =>
    refused(
      cp.send("PUT", s"/organizations/${id(org)}/name", Some("""{"name":"X"}"""), as = id(person))
    )
  }
  When("{string} creates the project {string} in {string}") {
    (person: String, project: String, org: String) =>
      refused(
        cp.send(
          "POST",
          s"/projects/${id(project)}",
          Some(s"""{"name":"x","organizationId":"${id(org)}"}"""),
          as = id(person)
        )
      )
  }
  When("{string} makes a grant in the project {string}") { (person: String, project: String) =>
    refused(
      cp.send(
        "POST",
        s"/projects/${id(project)}/grants",
        Some(s"""{"grantee":"service:${id("lab")}/results","target":{"kind":"erasure"}}"""),
        as = id(person)
      )
    )
  }

  // ── limiting ──────────────────────────────────────────────────────────────

  private def limit(person: String, project: String): (Int, String) =
    val org = organizationOfProject(project)
    cp.send(
      "PUT",
      s"/organizations/${id(org)}/members/${id(person)}/projects",
      Some(s"""{"projects":["${id(project)}"]}"""),
      as = ownerOf(org)
    )

  When("{string} limits {string} to the project {string}") {
    (_: String, person: String, project: String) => answered = limit(person, project)
  }
  Then(
    "{string} asking for the project {string} is given the same answer as for a project that never existed"
  ) { (person: String, project: String) =>
    assertEquals(answered._1, 204, answered._2)
    asks(project)(p => cp.send("GET", s"/projects/$p", as = id(person)))
    sameAsNever(project, ask("never-was"))
  }
  Then("once {string} removes the limit, {string} is shown the project {string}") {
    (_: String, person: String, project: String) =>
      val org     = organizationOfProject(project)
      val removed = cp.send(
        "DELETE",
        s"/organizations/${id(org)}/members/${id(person)}/projects",
        as = ownerOf(org)
      )
      assertEquals(removed._1, 204, removed._2)
      assertEquals(cp.send("GET", s"/projects/${id(project)}", as = id(person))._1, 200)
  }
  Then("the change is refused")(() => assertEquals(answered._1, 409, answered._2))
  Then("the refusal says that an owner is a member of every project") { () =>
    assert(answered._2.contains("an owner is a member of every project"), answered._2)
  }

  private def members(org: String): Vector[MemberSummary] =
    world
      .read[MembersResponse](
        cp.send("GET", s"/organizations/${id(org)}/members", as = ownerOf(org))
      )
      .members
  private def memberIn(org: String, person: String): MemberSummary =
    members(org).find(_.subject == id(person)).getOrElse(fail(s"$person is not a member of $org"))

  Then("{string} is still an owner of {string}") { (person: String, org: String) =>
    val held = memberIn(org, person)
    assertEquals((held.role, held.projects), (Role.Owner, None))
  }
  Given("{string} has the project {string}, which has no services") { (org: String, name: String) =>
    project(name, org)
  }
  When("{string} deletes the project {string}") { (_: String, name: String) =>
    val deleted =
      cp.send("DELETE", s"/projects/${id(name)}", as = ownerOf(organizationOfProject(name)))
    assertEquals(deleted._1, 204, deleted._2)
  }
  Then("the members of {string} show {string} as a member of the project {string} and of no other") {
    (org: String, person: String, project: String) =>
      assertEquals(memberIn(org, person).projects, Some(Vector(id(project))))
  }

  private def listedMember(person: String): MemberSummary =
    world
      .read[MembersResponse](answered)
      .members
      .find(_.subject == id(person))
      .getOrElse(fail(answered._2))
  Then("{string} is shown {string} as a member of the project {string}") {
    (_: String, person: String, project: String) =>
      assertEquals(listedMember(person).projects, Some(Vector(id(project))))
  }
  Then("{string} is shown {string} as a member of every project") { (_: String, person: String) =>
    assertEquals(listedMember(person).projects, None)
  }
  When("{string} lists the projects with a token under the leave")((_: String) =>
    takeToken(theLeave)
  )

  // ── beside the scenarios ──────────────────────────────────────────────────

  test("a member of named projects is shown the organization counted over them, and no quota") {
    organization("acme", Some("ada"))
    Vector("shop", "lab").foreach(project(_, "acme"))
    service("cart", "shop", acts = false)
    service("results", "lab", acts = false)
    cp.administrator(id("root"))
    val set = cp.send(
      "PUT",
      s"/organizations/${id("acme")}/quota",
      Some("""{"projects":5}"""),
      as = id("root")
    )
    assertEquals(set._1, 204, set._2)
    memberOf("bob", "acme", "shop")
    val path  = s"/organizations/${id("acme")}"
    val whole = world.read[OrganizationSummary](cp.send("GET", path, as = ownerOf("acme")))
    val his   = world.read[OrganizationSummary](cp.send("GET", path, as = id("bob")))
    assertEquals(whole.quota.flatMap(_.projects), Some(5))
    assertEquals(his.quota, None)
    assertEquals((his.projects, his.usage, his.role), (1, Usage(1, 1, 1), Some(Role.Member)))
    cp.eventually("his listing says the same") {
      world
        .read[Vector[OrganizationSummary]](cp.send("GET", "/organizations", as = id("bob")))
        .find(_ == his)
    }: Unit
  }
