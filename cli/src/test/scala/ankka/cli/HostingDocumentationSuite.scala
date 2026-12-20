package ankka.cli

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*

/**
 * What the published documentation and the skills say about hosting, held to their text: one test
 * per scenario of `features/documentation/hosting.feature`. Each rule is a function of the text
 * that answers what is wrong with it, and is given the old way of saying it as well as the
 * repository's own pages, so a rule that can find nothing fails.
 *
 * It is in `cli` because the table of languages and hostings is held to `Language.hostings`.
 */
class HostingDocumentationSuite extends munit.FunSuite:

  import HostingDocumentationSuite.*

  private lazy val root: Path =
    var dir = Path.of("").toAbsolutePath
    while !Files.isDirectory(dir.resolve("docs/reference")) do dir = dir.getParent
    dir

  private def read(path: String): String = Files.readString(root.resolve(path))
  private def flat(path: String): String = read(path).replaceAll("\\s+", " ")

  private lazy val hosting     = read("docs/concepts/hosting.md")
  private lazy val limitations = entries(read("docs/reference/limitations.md"))

  private lazy val references: Vector[Path] =
    val dir = Files.list(root.resolve("docs/reference"))
    try dir.iterator.asScala.filter(_.toString.endsWith("-sdk.md")).toVector.sorted
    finally dir.close()

  test("the documentation says what a process cannot do, in one place") {
    assert(hosting.contains("| A process cannot |"), "no table of what a process cannot do")
    assertEquals(references.size, 7)
    for page <- references do
      assertEquals(referenceProblems(Files.readString(page)), Vector.empty, page.toString)

    assertEquals(referenceProblems("# SDK\n").size, 1, "a page that links nothing passed")
    assertEquals(
      referenceProblems("(../concepts/hosting.md)\n| A process cannot | So |").size,
      1,
      "a page that repeats the table passed"
    )
  }

  test("the documentation says which hostings each language has") {
    assertEquals(hostingsProblems(hosting), Vector.empty)
    val embedded = hosting.replace("| Rust | `process` |", "| Rust | `embedded` |")
    assertEquals(hostingsProblems(embedded).size, 1)
    assertEquals(hostingsProblems("no table").size, 7)
    assertEquals(Language.Rust.hostings, Vector("process"))
  }

  test("the documentation of the Rust SDK shows a service hosted as a process") {
    val page = read("docs/reference/rust-sdk.md")
    assertEquals(rustReferenceProblems(page), Vector.empty)
    val unshown = page.replace("main.rs#process-main", "main.rs#other")
    assertEquals(rustReferenceProblems(unshown).size, 1)
    assertEquals(rustReferenceProblems("A Rust service is a program.").size, 2)
  }

  test("the documentation's limitations name a hosting where the hosting is the cause") {
    assert(limitations.size > 100, s"only ${limitations.size} limitations were read")
    assertEquals(limitations.flatMap(limitProblems), Vector.empty)

    for old <- Vector(
        "**A Python, TypeScript or Go service has no certificate.** The sidecar holds it.",
        "**A Python, TypeScript, Rust or Go process serves no gRPC.** Its sidecar serves HTTP."
      )
    do assertEquals(limitProblems(old).size, 1, s"the old wording passed: $old")
  }

  test("a coding agent asked for a Rust service writes a process") {
    val rust = flat("tools/docs/skill/ankka-rust/SKILL.md")
    assertEquals(rustSkillProblems(rust), Vector.empty)
    assertEquals(rustSkillProblems("A Rust service is a program.").size, 2)
  }

object HostingDocumentationSuite:

  /** The list entries of a page, each on one line. */
  def entries(page: String): Vector[String] =
    page.split("\n(?=- |#|\n)").toVector.map(_.trim).filter(_.startsWith("- ")).map {
      _.drop(2).replaceAll("\\s+", " ")
    }

  def referenceProblems(page: String): Vector[String] =
    Vector(
      Option.unless(page.contains("(../concepts/hosting.md)"))("links no page about hosting"),
      Option.when(page.contains("| A process cannot |"))("repeats the hosting page's table")
    ).flatten

  /** Every language a component is written in: `web` is a program that only serves HTTP. */
  private def languages: Vector[Language] = Language.values.toVector.filterNot(_ == Language.Web)

  /** One problem for each language whose row is missing or differs from `Language.hostings`. */
  def hostingsProblems(page: String): Vector[String] =
    val row   = """\| (\w+) \| (.+) \|""".r
    val table = page.split("<!-- hostings:(start|end) -->").lift(1).getOrElse("")
    val said  = table.linesIterator.collect { case row(language, hostings) =>
      language.toLowerCase -> hostings.split(", ").map(_.replace("`", "")).toVector
    }.toMap
    languages.flatMap { language =>
      Option.unless(said.get(language.id).contains(language.hostings))(
        s"${language.id}: the page says ${said.get(language.id)}, the CLI ${language.hostings}"
      )
    }

  def rustReferenceProblems(page: String): Vector[String] =
    val flat = page.replaceAll("\\s+", " ")
    Vector(
      Option.unless(page.contains("src/main.rs#process-main -->"))("shows no process"),
      Option.unless(flat.contains("A Rust service is hosted as a **process**"))(
        "says not how a Rust service is hosted"
      )
    ).flatten

  def rustSkillProblems(skill: String): Vector[String] =
    Vector(
      Option.unless(skill.contains("**A Rust service is hosted as a process**"))(
        "does not say a Rust service is hosted as a process"
      ),
      Option.unless(skill.contains("\"hosting\": \"process\""))(
        "does not say what the descriptor declares"
      )
    ).flatten

  /** The languages hosted as a process, named as the subject of a limit. */
  private val LanguagesForProcess =
    "(?i)\\ba python, typescript(, rust|, go)*,? (or|and) (go|rust) (service|process)\\b".r

  def limitProblems(entry: String): Vector[String] =
    LanguagesForProcess
      .findFirstIn(entry)
      .map(m => s"names languages for a process's limit ($m): $entry")
      .toVector
