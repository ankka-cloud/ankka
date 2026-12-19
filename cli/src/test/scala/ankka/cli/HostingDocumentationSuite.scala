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

  private lazy val skills: Vector[(String, String)] =
    val dir = Files.list(root.resolve("tools/docs/skill"))
    try
      dir.iterator.asScala.toVector
        .map(_.resolve("SKILL.md"))
        .filter(Files.isRegularFile(_))
        .map(p => p.getParent.getFileName.toString -> Files.readString(p))
    finally dir.close()

  test("the documentation says what a process and a module each cannot do, in one place") {
    assert(hosting.contains("| A process cannot |"), "no table of what a process cannot do")
    assert(hosting.contains("| A module cannot |"), "no table of what a module cannot do")
    assertEquals(references.size, 7)
    for page <- references do
      assertEquals(referenceProblems(Files.readString(page)), Vector.empty, page.toString)

    assertEquals(referenceProblems("# SDK\n").size, 1, "a page that links nothing passed")
    assertEquals(
      referenceProblems("(../concepts/hosting.md)\n| A module cannot | Instead |").size,
      1,
      "a page that repeats the table passed"
    )
  }

  test("the documentation says which hostings each language has") {
    assertEquals(hostingsProblems(hosting), Vector.empty)
    val moduleOnly = hosting.replace("| Rust | `process`, `wasm` |", "| Rust | `wasm` |")
    assertEquals(hostingsProblems(moduleOnly).size, 1)
    assertEquals(hostingsProblems("no table").size, 7)
  }

  test("the documentation says which languages can be hosted as a module today") {
    val page = hosting.replaceAll("\\s+", " ")
    assert(page.contains("Rust is the one language with a module."))
    assertEquals(
      Language.values.filter(_.hostings.contains("wasm")).toVector,
      Vector(Language.Rust)
    )
    val promise =
      "(?i)(python|typescript|go)\\b[^.|]*\\bmodules?\\b[^.|]*\\b(will|soon|planned|later)".r
    assertEquals(promise.findFirstIn(page), None)
    assert(promise.findFirstIn("A Go module will follow.").isDefined)
  }

  test(
    "the documentation of the Rust SDK shows a service hosted as a process and as a module"
  ) {
    val page = read("docs/reference/rust-sdk.md")
    assertEquals(rustReferenceProblems(page), Vector.empty)
    val moduleAlone = page.replace("main.rs#process-main", "main.rs#other")
    assertEquals(rustReferenceProblems(moduleAlone).size, 1)
    assertEquals(rustReferenceProblems("A Rust service is a module.").size, 3)
  }

  test("the documentation's limitations name a hosting where the hosting is the cause") {
    assert(limitations.size > 100, s"only ${limitations.size} limitations were read")
    for (what, marks) <- ModuleLimits do
      assert(limitations.exists(e => marks.matches(e)), s"no limitation says a module cannot $what")
    assertEquals(limitations.flatMap(limitProblems), Vector.empty)

    for old <- Vector(
        "**A Rust service cannot hold a socket.** It answers every request whole.",
        "**A Rust module cannot stream.** It answers every call whole.",
        "**A Python, TypeScript or Go service has no certificate.** The sidecar holds it."
      )
    do assertEquals(limitProblems(old).size, 1, s"the old wording passed: $old")
  }

  test("no page of the documentation names Rust where a module is what is meant") {
    val stream = Files.walk(root.resolve("docs"))
    val pages  =
      try stream.iterator.asScala.filter(_.toString.endsWith(".md")).toVector.sorted
      finally stream.close()
    assert(pages.size > 100, s"only ${pages.size} pages were read")
    for page <- pages do
      assertEquals(pageProblems(Files.readString(page)), Vector.empty, page.toString)

    for old <- Vector(
        "A service written in Rust is a WebAssembly module the runtime loads, and the rule is the same.",
        "Rust services are WebAssembly modules.",
        "A Rust service cannot hold a socket.",
        "| Rust | `cargo module`, then its runtime loads the module | `services/<service>` |"
      )
    do assertEquals(pageProblems(old).size, 1, s"the old wording passed: $old")
  }

  test("a coding agent asked for a Rust service writes a process unless a module is asked for") {
    val rust = flat("tools/docs/skill/ankka-rust/SKILL.md")
    assertEquals(rustSkillProblems(rust), Vector.empty)
    assertEquals(
      rustSkillProblems("A Rust service is built to a WebAssembly module.").size,
      2
    )
    assert(skills.size > 10, s"only ${skills.size} skills were read")
    for (name, text) <- skills do
      val sentences = text.replaceAll("\\s+", " ").split("(?<=[.:;]) ").toVector
      assertEquals(sentences.filter(RustForModule.findFirstIn(_).isDefined), Vector.empty, name)
    assert(RustForModule.findFirstIn("A Rust service cannot stream a reply.").isDefined)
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
      Option.when(page.contains("| A module cannot |"))("repeats the hosting page's table")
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
      Option.unless(page.contains("src/lib.rs#module -->"))("shows no module"),
      Option.unless(
        flat.contains(
          "The crate builds a **process** unless the project says it builds a **module**."
        )
      )("says not which a service is when the project names neither")
    ).flatten

  def rustSkillProblems(skill: String): Vector[String] =
    Vector(
      Option.unless(skill.contains("**Write a process unless a module is asked for.**"))(
        "does not say a process is written when no hosting is asked for"
      ),
      Option.unless(skill.contains("does less: no sockets, no streaming routes"))(
        "does not say what a module cannot do"
      )
    ).flatten

  /** What each of a module's limits reads like, from the hosting page's table. */
  val ModuleLimits: Vector[(String, scala.util.matching.Regex)] = Vector(
    "hold a socket"              -> "(?i).*\\bmodule\\b.*cannot declare a socket.*".r,
    "stream"                     -> "(?i).*\\bmodule cannot stream\\b.*".r,
    "forward notifications"      -> "(?i).*\\bmodule cannot forward\\b.*".r,
    "watch a view"               -> "(?i).*\\bmodule reads a view whole\\b.*".r,
    "wait for an approval"       -> "(?i).*\\bmodule's agents take no part in approvals\\b.*".r,
    "make two calls at once"     -> "(?i).*\\bmodule's calls are answered one after another\\b.*".r,
    "keep an object of any size" -> "(?i).*\\bmodule's objects are at most 4,000,000 bytes\\b.*".r,
    "be interrupted"             -> "(?i).*\\bmodule cannot be interrupted\\b.*".r,
    "be debugged in place"       -> "(?i).*\\bmodule cannot be debugged in place\\b.*".r
  )

  /** Rust named as the cause of what is a module's limit. */
  val RustForModule: scala.util.matching.Regex =
    ("(?i)(\\brust module\\b|\\brust (service|agent|route|endpoint)s? (cannot|can not|never|has no|answers? (every )?\\w+ whole))" +
      "|(\\bin rust[^.]*\\bcannot stream\\b)").r

  /** Rust said to be a module, where it is hosted as either. */
  private val RustIsAModule =
    ("(?i)\\b(written in rust|rust services?) (is|are) (a |an )?(webassembly |wasm )?modules?\\b" +
      "|\\| rust \\| `cargo module`").r

  /** The sentences of a page, its code left out, that name Rust where a module is meant. */
  def pageProblems(page: String): Vector[String] =
    page
      .replaceAll("(?s)```.*?```", "")
      .replaceAll("\\s+", " ")
      .split("(?<=[.:;]) ")
      .toVector
      .filter(s => RustForModule.findFirstIn(s).orElse(RustIsAModule.findFirstIn(s)).isDefined)

  /** The languages hosted as a process, named as the subject of a limit. */
  private val LanguagesForProcess =
    "(?i)\\ba python, typescript(, rust|, go)*,? (or|and) (go|rust) (service|process)\\b".r

  def limitProblems(entry: String): Vector[String] =
    Vector(
      RustForModule.findFirstIn(entry).map(m => s"names Rust for a module's limit ($m): $entry"),
      LanguagesForProcess
        .findFirstIn(entry)
        .map(m => s"names languages for a process's limit ($m): $entry")
    ).flatten
