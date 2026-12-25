package ankka.controlplane.leaves

import ankka.controlplane.api.*
import ankka.controlplane.api.Wire.given
import ankka.controlplane.application.{OrganizationEntity, ProjectEntity}

/** `features/organizations/may-read.feature`, over the control plane in this JVM. */
class MayReadFeatures extends ProjectMemberSteps("../features/organizations/may-read.feature"):

  private var recorded = Vector.empty[Int]

  /** How much is journalled of everything the question touches. */
  private def journalled: Vector[Int] =
    Vector(
      journal(OrganizationEntity.componentId, id("acme")).size,
      journal(ProjectEntity.componentId, id("shop")).size
    ) ++ leaves.map((_, leave) => journal(LeaveEntity.componentId, leave.id).size)

  Given("an organization {string} with the project {string}, of which {string} is not a member") {
    (org: String, name: String, _: String) => project(name, org)
  }
  Given("{string} is not a member of {string}")((_: String, org: String) => organization(org))
  Given("{string} has given the service {string} a read-only leave with the reference {string}") {
    (person: String, name: String, reference: String) =>
      service(name, "shop", acts = true)
      granted(name, person, reference)
  }

  private def readers(person: String, project: String) = s"/projects/$project/readers/${id(person)}"

  When("{string} asks whether {string} may read the project {string}") {
    (asker: String, person: String, project: String) =>
      recorded = journalled
      answered = cp.send("GET", readers(person, id(project)), as = id(asker))
      remember("project", project)
      remember("never", cp.send("GET", readers(person, "never-was"), as = id(asker))._2)
  }
  When(
    "{string} asks whether {string} may read the project {string} with a token under the leave"
  ) { (_: String, person: String, project: String) =>
    takeToken(theLeave)
    answered = world.under(token, "GET", readers(person, id(project)))
  }

  Then("{string} is told that {string} may read the project {string}") {
    (_: String, person: String, _: String) =>
      assertEquals(world.read[MayRead](answered), MayRead(id(person), mayRead = true))
  }
  Then("{string} is told that {string} may not read the project {string}") {
    (_: String, person: String, _: String) =>
      assertEquals(world.read[MayRead](answered), MayRead(id(person), mayRead = false))
  }
  Then("{string} is given the same answer as for a project that never existed") { (_: String) =>
    sameAsNever(remembered("project"), (404, remembered("never")))
  }
  Then("the read counts of the leave {string} gave show nothing") { (person: String) =>
    val counts = world.read[LeaveReadCounts](
      cp.send("GET", s"/leaves/${leaveOf(person).id}/reads", as = id(person))
    )
    assertEquals(counts.readings, Vector.empty)
  }
  Then("nothing is recorded as done by {string}") { (_: String) =>
    assert(recorded.nonEmpty)
    assertEquals(journalled, recorded)
  }
