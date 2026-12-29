package ankka.http

import com.typesafe.config.ConfigFactory

import java.nio.file.{Files, Path}
import java.nio.file.attribute.FileTime
import scala.concurrent.duration.DurationInt

/** What a service is told of its organization, in the file beside its project's grants (073). */
class ActingFileSuite extends munit.FunSuite:

  private def write(file: Path, text: String, at: Long): Unit =
    Files.writeString(file, text)
    Files.setLastModifiedTime(file, FileTime.fromMillis(at)): Unit

  private def inDirectory(): Path = Files.createTempDirectory("acting").resolve("acting.json")

  test("a missing file refuses nothing and names no organization") {
    assertEquals(
      ActingFile(inDirectory(), 0.millis).standing,
      ActingStanding(None, refused = false)
    )
  }

  test("the file says the organization and whether it refuses, and is read again when it moves") {
    val file = inDirectory()
    write(file, """{"organization":"acme","refused":false,"later":1}""", 1_000_000L)
    val acting = ActingFile(file, 0.millis)
    assertEquals(acting.standing, ActingStanding(Some("acme"), refused = false))
    write(file, """{"organization":"acme","refused":true}""", 2_000_000L)
    assertEquals(acting.standing, ActingStanding(Some("acme"), refused = true))
    Files.delete(file)
    assertEquals(acting.standing, ActingStanding())
  }

  test("the file says whether only leaves that allow changes are refused, and a missing key no") {
    val file = inDirectory()
    write(file, """{"organization":"acme","refused":false,"changesRefused":true}""", 1_000_000L)
    val acting = ActingFile(file, 0.millis)
    assertEquals(acting.standing, ActingStanding(Some("acme"), changesRefused = true))
    // As an operator of the release before writes it.
    write(file, """{"organization":"acme","refused":false}""", 2_000_000L)
    assertEquals(acting.standing, ActingStanding(Some("acme")))
  }

  test("a file that cannot be read keeps what was last read, and is read again once it can be") {
    val file = inDirectory()
    write(file, """{"organization":"acme","refused":true}""", 1_000_000L)
    val acting = ActingFile(file, 0.millis)
    write(file, """{"organization":""", 2_000_000L)
    assertEquals(acting.standing, ActingStanding(Some("acme"), refused = true))
    write(file, """{"organization":"acme"}""", 3_000_000L)
    assertEquals(acting.standing, ActingStanding(Some("acme"), refused = false))
  }

  test("a change is not looked for within the interval, and is found after it") {
    val file = inDirectory()
    write(file, """{"organization":"acme"}""", 1_000_000L)
    val rarely = ActingFile(file, 1.hour)
    val often  = ActingFile(file, 50.millis)
    write(file, """{"organization":"acme","refused":true}""", 2_000_000L)
    assert(!rarely.standing.refused)
    Thread.sleep(80)
    assert(often.standing.refused)
  }

  test("a deployed service's file is beside its project's declarations; elsewhere there is none") {
    val file = inDirectory()
    write(file, """{"organization":"acme"}""", 1_000_000L)
    def from(declarations: String) = ActingFile.fromConfig(
      ConfigFactory.parseString(
        s"""ankka.grants { declarations = "$declarations", reload-interval = 10s }"""
      )
    )
    assertEquals(
      from(file.resolveSibling("topics.json").toString).map(_.standing.organization),
      Some(Some("acme"))
    )
    assertEquals(from("").map(_.standing), None)
  }
