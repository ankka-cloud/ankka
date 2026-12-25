package ankka.controlplane.leaves

/**
 * What the features about members of named projects and about who may read share (feature 073): an
 * organization with an owner the feature names, its projects, and a member of some of them.
 */
abstract class ProjectMemberSteps(feature: String) extends LeaveSteps(feature):

  Given("an organization {string} whose owner is {string}")((org: String, owner: String) =>
    organization(org, Some(owner))
  )
  Given("{string} has the projects {string} and {string}") {
    (org: String, one: String, other: String) =>
      project(one, org)
      project(other, org)
  }
  Given("{string} is a member of the project {string} of {string} and of no other") {
    (person: String, project: String, org: String) => memberOf(person, org, project)
  }
  Given("{string} is a member of the projects {string} and {string} of {string} and of no other") {
    (person: String, one: String, other: String, org: String) => memberOf(person, org, one, other)
  }
  Given("a deployed service {string} that declares that it acts for people") { (name: String) =>
    service(name, "shop", acts = true)
  }

  protected def invite(email: String, org: String, projects: String*): (Int, String) =
    cp.send(
      "POST",
      s"/organizations/${id(org)}/members",
      Some(
        s"""{"email":"$email","projects":[${projects.map(p => s"\"${id(p)}\"").mkString(",")}]}"""
      ),
      as = ownerOf(org)
    )

  /** Invited so, and seated by their first request. */
  protected def memberOf(person: String, org: String, projects: String*): Unit =
    val invited = invite(s"${id(person)}@example.test", org, projects*)
    assertEquals(invited._1, 204, invited._2)
    val first = cp.send("GET", s"/projects/${id(projects.head)}", as = id(person))
    assertEquals(first._1, 200, first._2)

  /** What `answered` is held to: the same thing asked of a project nobody ever made. */
  protected def sameAsNever(project: String, never: (Int, String)): Unit =
    assertEquals(answered._1, 404)
    assertEquals(answered._2.replace(id(project), "never-was"), never._2)
    assertEquals(never._1, 404)
