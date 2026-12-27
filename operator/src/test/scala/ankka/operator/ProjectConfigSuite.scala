package ankka.operator

import ankka.crd.{AnkkaProjectSpec, ProjectActing}

import scala.jdk.CollectionConverters.*

/**
 * What of a project's ConfigMap a token under a leave is judged by (feature 073): the files a
 * service finds beside its declarations, through the mount every pod already has.
 */
class ProjectConfigSuite extends munit.FunSuite:

  private val issuer = Settings.MachineIssuer("https://api.example.test", "https://cp/jwks.json")

  private def files(spec: AnkkaProjectSpec, machines: Option[Settings.MachineIssuer] = None) =
    ProjectConfig.configMap("ankka-lab", spec, machines).getData.asScala.toMap

  test("the project's organization and its refusal are a file of their own") {
    val admitted = files(AnkkaProjectSpec("lab", acting = Some(ProjectActing("globex", false))))
    assertEquals(
      admitted("acting.json"),
      """{"organization":"globex","refused":false,"changesRefused":false}"""
    )
    val refused = files(AnkkaProjectSpec("lab", acting = Some(ProjectActing("globex", true))))
    assertEquals(
      refused("acting.json"),
      """{"organization":"globex","refused":true,"changesRefused":false}"""
    )
    val changes =
      files(AnkkaProjectSpec("lab", acting = Some(ProjectActing("globex", false, true))))
    assertEquals(
      changes("acting.json"),
      """{"organization":"globex","refused":false,"changesRefused":true}"""
    )
    assertEquals(admitted - "acting.json", refused - "acting.json", "and nothing else moves")
  }

  test("a resource an older control plane wrote has no such file") {
    assertEquals(files(AnkkaProjectSpec("lab")).keySet, Set("topics.json", "grants.json"))
  }

  test("where the platform's tokens come from is there with no machine and no grant") {
    assertEquals(
      files(AnkkaProjectSpec("lab"), Some(issuer)).get("machines.json"),
      Some("""{"issuer":"https://api.example.test","jwksUrl":"https://cp/jwks.json"}""")
    )
  }
