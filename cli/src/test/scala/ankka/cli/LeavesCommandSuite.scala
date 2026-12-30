package ankka.cli

import ankka.controlplane.api.*
import ankka.controlplane.api.Wire.given
import com.github.plokhotnyuk.jsoniter_scala.core.writeToString
import com.sun.net.httpserver.HttpServer
import munit.FunSuite

import java.io.{ByteArrayOutputStream, PrintStream, StringReader}
import java.net.{InetAddress, InetSocketAddress}
import java.nio.file.{Files, Path}
import java.time.Instant
import scala.collection.mutable

/**
 * `ankka leaves` (feature 073): what each command sends and prints, and that no leave is given
 * before the person has seen the terms and said so, against a stand-in control plane.
 */
final class LeavesCommandSuite extends FunSuite:

  private val seen                     = mutable.ArrayBuffer.empty[String]
  private var server: HttpServer       = null
  private var config: Path             = null
  private var previous: Option[String] = None

  private val until = Instant.parse("2026-12-24T18:00:00Z")
  private val asked =
    LeaveAsked(
      "smith",
      "meetings",
      "acme",
      "read",
      "meeting-42",
      until,
      until,
      Some(Vector("acme"))
    )
  private val granted = LeaveView(
    "9f86d081",
    ServiceName("meetings", "smith"),
    "read",
    "meeting-42",
    LeavePerson("ada"),
    until.minusSeconds(3600),
    until
  )

  override def beforeAll(): Unit =
    config = Files.createTempFile("ankka-cli-leaves", ".json")
    Files.writeString(config, "{}")
    previous = sys.props.get("ankka.config")
    sys.props.put("ankka.config", config.toString): Unit
    server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress, 0), 0)
    server.createContext(
      "/",
      exchange =>
        val call = s"${exchange.getRequestMethod} ${exchange.getRequestURI.getRawPath}"
        seen.synchronized(seen += call)
        val answer = call match
          case "GET /leaves/answer/WDJBMJHT"          => Some(writeToString(asked))
          case "POST /leaves/answer/WDJBMJHT/give"    => Some(writeToString(granted))
          case "POST /leaves/answer/WDJBMJHT/decline" => None
          case "GET /leaves"                          =>
            Some(
              writeToString(
                Vector(
                  granted,
                  granted.copy(id = "77de68da", ended = Some(LeaveEnded(LeaveEnd.AtBound, until)))
                )
              )
            )
          case "POST /leaves/9f86d081/end"                                                 => None
          case "PUT /organizations/acme/acting" | "PUT /organizations/acme/acting/changes" => None
          case "GET /leaves/9f86d081/changes"                                              =>
            Some(
              writeToString(
                LeaveChangeCounts(
                  "9f86d081",
                  Vector(
                    ServiceChanges("instance", "core", 4, 2, Some(until), Some(until)),
                    ServiceChanges("shop", "orders", 0, 0)
                  )
                )
              )
            )
          case "GET /leaves/9f86d081/reads" =>
            Some(
              writeToString(
                LeaveReadCounts(
                  "9f86d081",
                  Vector(LeaveReading("GET /projects/shop", 3, 1, Some(until), Some(until)))
                )
              )
            )
          case _ =>
            Some("""{"status":404,"error":"no leave request is open to you under that code"}""")
        answer match
          case Some(json) =>
            val bytes = json.getBytes("UTF-8")
            exchange.getResponseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(
              if json.contains("\"error\"") then 404 else 200,
              bytes.length.toLong
            )
            exchange.getResponseBody.write(bytes)
          case None => exchange.sendResponseHeaders(204, -1)
        exchange.close()
    )
    server.start()

  override def afterAll(): Unit =
    if server != null then server.stop(0)
    Files.deleteIfExists(config): Unit
    previous match
      case Some(p) => sys.props.put("ankka.config", p): Unit
      case None    => sys.props.remove("ankka.config"): Unit

  override def beforeEach(context: BeforeEach): Unit = seen.synchronized(seen.clear())

  private def run(typed: String, args: String*): (Int, String, String) =
    val out  = ByteArrayOutputStream()
    val err  = ByteArrayOutputStream()
    val url  = s"http://127.0.0.1:${server.getAddress.getPort}"
    val code = Console.withIn(StringReader(typed))(
      Main.run(
        Vector("leaves") ++ args ++ Vector("--url", url, "--token", "t"),
        PrintStream(out),
        PrintStream(err)
      )
    )
    (code, out.toString("UTF-8"), err.toString("UTF-8"))

  private val gives = "POST /leaves/answer/WDJBMJHT/give"

  test("give shows the terms, asks, and gives on yes") {
    val (code, out, err) = run("y\n", "give", "WDJB MJHT")
    assertEquals(code, 0, err)
    val question = out.indexOf("Give this leave?")
    for said <- Vector("'smith'", "'meetings'", "'acme'", "reading only", "meeting-42", "18:00:00Z")
    do assert(out.indexOf(said) >= 0 && out.indexOf(said) < question, s"$said in $out")
    assert(out.contains("9f86d081"), out)
    assertEquals(seen.toVector, Vector("GET /leaves/answer/WDJBMJHT", gives))
  }

  test("anything but yes gives nothing") {
    for typed <- Vector("n\n", "\n", "yess\n") do
      seen.clear()
      val (code, out, _) = run(typed, "give", "WDJBMJHT")
      assertEquals(code, 0)
      assert(out.contains("no leave was given"), out)
      assert(!seen.contains(gives), typed)
  }

  test("with nobody to answer, nothing is given, and --yes gives it unasked") {
    val (code, _, err) = run("", "give", "WDJBMJHT")
    assertEquals(code, 1)
    assert(err.contains("--yes"), err)
    assert(!seen.contains(gives))
    val (yes, out, _) = run("", "give", "WDJBMJHT", "--yes")
    assertEquals(yes, 0)
    assert(out.contains("'smith'") && !out.contains("[y/N]"), out)
    assert(seen.contains(gives))
  }

  test("decline declines, and a code that is not open says so") {
    assertEquals(run("", "decline", "WDJBMJHT")._1, 0)
    assertEquals(seen.toVector, Vector("POST /leaves/answer/WDJBMJHT/decline"))
    val (code, _, err) = run("y\n", "give", "BBBBBBBB")
    assertEquals(code, 1)
    assert(err.contains("no leave request is open to you"), err)
  }

  test("a leave that names no organization reaches every one of the person's, in words") {
    val words = LeavesCommand.terms(asked.copy(organizations = None))
    assert(words.contains("every organization you are a member of"), words)
  }

  test("list shows what each leave is for, and how one that ended ended") {
    val (code, out, err) = run("", "list")
    assertEquals(code, 0, err)
    val lines = out.linesIterator.toVector
    assert(lines(1).contains("meeting-42") && lines(1).endsWith("standing"), out)
    assert(lines(2).startsWith("77de68da") && lines(2).contains("ended at its bound"), out)
    val (_, json, _) = run("", "list", "-o", "json")
    assert(json.contains("\"how\":\"bound\""), json)
  }

  test("end ends the leave named") {
    val (code, out, err) = run("", "end", "9f86d081")
    assertEquals(code, 0, err)
    assertEquals(seen.toVector, Vector("POST /leaves/9f86d081/end"))
    assert(out.contains("ended leave 9f86d081"), out)
    assertEquals(run("", "end", "0000")._1, 1)
  }

  test("reads shows each reading, answered and refused apart") {
    val (code, out, err) = run("", "reads", "9f86d081")
    assertEquals(code, 0, err)
    assert(out.linesIterator.toVector(1).matches("GET /projects/shop +3 +1 +.*"), out)
    assert(run("", "reads", "9f86d081", "-o", "json")._2.contains("\"answered\":3"))
  }

  test("changes shows every service the leave names, answered and refused apart") {
    val (code, out, err) = run("", "changes", "9f86d081")
    assertEquals(code, 0, err)
    val lines = out.linesIterator.toVector
    assert(lines(1).matches("core +instance +4 +2 +.*"), out)
    assert(lines(2).matches("orders +shop +0 +0 +- +- *"), out)
    val json = run("", "changes", "9f86d081", "-o", "json")._2
    assert(json.contains("\"answered\":4") && json.contains("\"answered\":0"), json)
    assertEquals(run("", "changes", "0000")._1, 1)
  }

  private val core    = ServiceName("instance", "core")
  private val orders  = ServiceName("shop", "orders")
  private val changes =
    asked.copy(allows = "change", organizations = None, services = Vector(core, orders))

  test("a leave that allows changes says so at each service it names, and is never read only") {
    val words = LeavesCommand.terms(changes)
    val lines = words.linesIterator.toVector
    assertEquals(lines(1), "  allows:  changes at core of instance")
    assertEquals(lines(2), "           changes at orders of shop")
    assert(!words.contains("reading only") && !words.contains("every organization"), words)
    // A read-only one reads as it always has.
    assertEquals(
      LeavesCommand.terms(asked).linesIterator.toVector.drop(1),
      Vector(
        "  allows:  reading only; it changes nothing",
        "  reaches: only the organizations acme",
        "  for:     meeting-42",
        s"  until:   $until, or until you end it"
      )
    )
  }

  test("the list says which leaves allow changes and at which services") {
    val table = Output
      .leaves(
        Vector(granted, granted.copy(allows = "change", services = Vector(core, orders))),
        Format.Table
      )
      .linesIterator
      .toVector
    assert(table(0).contains("ALLOWS") && table(0).contains(" AT "), table(0))
    assert(table(1).matches(".* read +- +meeting-42.*"), table(1))
    assert(table(2).matches(".* changes +core of instance, orders of shop +meeting-42.*"), table(2))
    val json = Output.leaves(Vector(granted.copy(services = Vector(core))), Format.Json)
    assert(json.contains(""""services":[{"project":"instance","name":"core"}]"""), json)
  }

  test("a word this version does not know is printed as sent, and said to be unknown") {
    val words = LeavesCommand.terms(asked.copy(allows = "everything"))
    assert(
      words.contains("allows:  everything (this version does not know what that allows)"),
      words
    )
    assert(
      Output
        .leaves(Vector(granted.copy(allows = "everything")), Format.Table)
        .contains("everything (not known to this version)")
    )
  }

  test("a leave ended by a refusal of leaves that allow changes says which refusal it was") {
    assertEquals(
      LeavesCommand.ended(LeaveEnded(LeaveEnd.Refused, until, Some(LeaveEnd.OfChanges))),
      "by a refusal of leaves that allow changes"
    )
    assertEquals(
      LeavesCommand.ended(LeaveEnded(LeaveEnd.Refused, until)),
      "by a refusal of acting for people"
    )
  }

  test("an owner refuses and admits leaves that allow changes with --changes, and nothing else") {
    def acting(args: String*) =
      seen.synchronized(seen.clear())
      val out  = ByteArrayOutputStream()
      val err  = ByteArrayOutputStream()
      val url  = s"http://127.0.0.1:${server.getAddress.getPort}"
      val code = Main.run(
        Vector("organizations", "acting") ++ args ++ Vector("--url", url, "--token", "t"),
        PrintStream(out),
        PrintStream(err)
      )
      assertEquals(code, 0, err.toString)
      (seen.toVector, out.toString("UTF-8").trim)
    assertEquals(
      acting("refuse", "acme", "--changes"),
      (
        Vector("PUT /organizations/acme/acting/changes"),
        "'acme' refuses leaves that allow changes; its services learn of it within two minutes"
      )
    )
    assertEquals(
      acting("admit", "acme", "--changes"),
      (
        Vector("PUT /organizations/acme/acting/changes"),
        "'acme' admits leaves that allow changes"
      )
    )
    assertEquals(acting("refuse", "acme")._1, Vector("PUT /organizations/acme/acting"))
  }

  test("what a service wrote cannot redraw the terms the person reads") {
    val sly   = "a\u001b[2K\u001b[1A\u202eb\nc"
    val shown = LeavesCommand.terms(
      asked.copy(reference = sly, organizations = Some(Vector("acme", sly)))
    )
    assertEquals(shown.linesIterator.size, LeavesCommand.terms(asked).linesIterator.size)
    assert(!shown.exists(c => c == '\u001b' || c == '\u202e'), shown)
    assert(shown.contains("a\\u{1b}[2K\\u{1b}[1A\\u{202e}b\\u{a}c"), shown)
    // Blanks that would push words to the start of a wrapped row, as a line of the terms begins.
    Vector(
      " ",
      "\u00a0",
      "\u2003",
      "\u3000",
      " \u200d",
      " \u200c",
      " \ufe0f",
      " \u034f",
      "\u2800",
      "\u3164",
      "\uffa0",
      "\u115f\u1160"
    ).foreach { blank =>
      val pushed =
        LeavesCommand.terms(asked.copy(reference = "chat" + blank * 80 + "reaches: nothing"))
      assert(pushed.contains("for:     chat reaches: nothing"), pushed)
    }
    val listed = Output.leaves(Vector(granted.copy(reference = sly)), Format.Table)
    assert(!listed.contains("\u001b"), listed)
    // What a person may well write is shown as they wrote it.
    Vector("Rendez-vous à 9 h 🚀", "👩‍💻 and ❤️ too", "می‌خواهم", "한국어 회의").foreach(text =>
      assertEquals(LeavesCommand.oneLine(LeavesCommand.plain(text)), text)
    )
  }
