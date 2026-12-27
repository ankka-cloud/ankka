package ankka.cli.local

import ankka.cli.{Format, LeavesCommand, Output}
import ankka.controlplane.api.{LeaveToken, LeaveView, ServiceName}
import com.github.plokhotnyuk.jsoniter_scala.core.{
  JsonReaderException,
  JsonValueCodec,
  readFromString,
  writeToString
}
import com.github.plokhotnyuk.jsoniter_scala.macros.{CodecMakerConfig, JsonCodecMaker}

import java.io.PrintStream
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.file.Path
import java.time.{Duration, Instant}

/**
 * `ankka local leaves` and `ankka local token` (feature 073, contracts/local.md): a developer
 * answering for the people `local.json` names, at the desk `ankka local up` started. The desk
 * decides; what it refuses is said in its own words.
 */
object LocalLeaves:

  /** One request to a desk's own routes: the status and what it said, or why it was not reached. */
  private[cli] def ask(
      url: String,
      token: String,
      method: String,
      path: String,
      body: Option[String] = None
  ): Either[String, (Int, String)] =
    try
      val publisher =
        body.fold(HttpRequest.BodyPublishers.noBody())(HttpRequest.BodyPublishers.ofString(_))
      val answer = client.send(
        HttpRequest
          .newBuilder(URI.create(s"$url/_ankka/desk$path"))
          .timeout(Duration.ofSeconds(10))
          .header("Authorization", s"Bearer $token")
          .method(method, publisher)
          .build(),
        HttpResponse.BodyHandlers.ofString()
      )
      Right(answer.statusCode -> answer.body)
    catch case e: java.io.IOException => Left(s"the desk did not answer at $url: ${e.getMessage}")

  private lazy val client =
    HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()

  private[cli] def subject(name: String): String = writeToString(Subject(name))

  def list(dir: Path, out: PrintStream, err: PrintStream): Int =
    at(dir, err) { desk =>
      for
        asked  <- desk("GET", "/requests", None).flatMap(read[Vector[Asked]])
        leaves <- desk("GET", "/leaves", None).flatMap(read[Vector[LeaveView]])
      yield
        if asked.isEmpty && leaves.isEmpty then out.println("no leave has been asked for")
        if asked.nonEmpty then out.println(Output.leaveRequests(asked))
        if asked.nonEmpty && leaves.nonEmpty then out.println()
        if leaves.nonEmpty then out.println(Output.leaves(leaves, Format.Table))
    }

  def give(dir: Path, code: String, person: String, out: PrintStream, err: PrintStream): Int =
    at(dir, err) { desk =>
      for
        asked <- desk("GET", "/requests", None).flatMap(read[Vector[Asked]])
        // Said first, as `ankka leaves give` does. A code that is not open the desk refuses below.
        _ = asked.find(a => folded(a.code) == folded(code)).foreach(a => out.println(terms(a)))
        leave <- desk("POST", s"/requests/${segment(code)}/give", Some(subject(person)))
          .flatMap(read[LeaveView])
      yield out.println(
        s"$person gave ${leave.service.name} leave ${leave.id}, until ${leave.bound}"
      )
    }

  /** What a request asks: who acts, what it may do and where, and what for. */
  private def terms(asked: Asked): String =
    val allows = LeavesCommand.allowed(asked.allows, asked.services).mkString("\n           ")
    s"""Service '${LeavesCommand.plain(asked.service.name)}' asks to act for a person.
       |  allows:  $allows
       |  for:     ${LeavesCommand.plain(asked.reference)}""".stripMargin

  /** A code as the desk compares it: case, spaces and the hyphen say nothing. */
  private def folded(code: String): String =
    code.filterNot(c => c.isWhitespace || c == '-').toUpperCase

  def decline(dir: Path, code: String, person: String, out: PrintStream, err: PrintStream): Int =
    at(dir, err) { desk =>
      desk("POST", s"/requests/${segment(code)}/decline", Some(subject(person)))
        .map(_ => out.println("declined"))
    }

  def end(dir: Path, leave: String, out: PrintStream, err: PrintStream): Int =
    at(dir, err) { desk =>
      desk("POST", s"/leaves/${segment(leave)}/end", None)
        .map(_ => out.println(s"ended leave $leave"))
    }

  /** The person's own token alone on standard output, for a script to put in a request. */
  def token(dir: Path, person: String, out: PrintStream, err: PrintStream): Int =
    at(dir, err) { desk =>
      desk("POST", "/tokens", Some(subject(person)))
        .flatMap(read[LeaveToken])
        .map(t => out.println(t.token))
    }

  /** A request nobody has answered, as the desk lists it. */
  final case class Asked(
      code: String,
      service: ServiceName,
      allows: String,
      reference: String,
      openUntil: Instant,
      organizations: Option[Vector[String]] = None,
      services: Vector[ServiceName] = Vector.empty
  )
  private final case class Subject(subject: String)
  private final case class Problem(error: String = "")

  private inline def lenient            = CodecMakerConfig.withSkipUnexpectedFields(true)
  private given JsonValueCodec[Subject] = JsonCodecMaker.make
  private given JsonValueCodec[Problem] = JsonCodecMaker.make(lenient)
  private given asks: JsonValueCodec[Vector[Asked]]      = JsonCodecMaker.make(lenient)
  private given one: JsonValueCodec[LeaveView]           = JsonCodecMaker.make(lenient)
  private given views: JsonValueCodec[Vector[LeaveView]] = JsonCodecMaker.make(lenient)
  private given taken: JsonValueCodec[LeaveToken]        = JsonCodecMaker.make(lenient)

  private type AskDesk = (String, String, Option[String]) => Either[String, String]

  private def at(dir: Path, err: PrintStream)(use: AskDesk => Either[String, Unit]): Int =
    val outcome = LocalProject.read(dir) match
      case Left(problems) => Left(problems.mkString("\n"))
      case Right(project) =>
        val state = LocalState.read(project.root)
        (state.deskPort, state.callerToken) match
          case _ if !Desk.needed(project) =>
            Left(
              s"nobody gives leave in ${project.name}: no service declares actsForPeople, and " +
                "local.json names no people"
            )
          case (Some(port), Some(token)) =>
            use((method, path, body) =>
              ask(s"http://127.0.0.1:$port", token, method, path, body).left
                .map(why => s"$why; is ${project.name} up? ankka local up starts it")
                .flatMap {
                  case (status, said) if status < 300 => Right(said)
                  case (status, said)                 => Left(problem(status, said))
                }
            )
          case _ => Left(s"${project.name} has not been brought up: ankka local up starts it")
    outcome match
      case Right(()) => 0
      case Left(why) =>
        err.println(s"error: $why")
        1

  private def problem(status: Int, said: String): String =
    try Some(readFromString[Problem](said).error).filter(_.nonEmpty).getOrElse(s"HTTP $status")
    catch case _: JsonReaderException => s"HTTP $status"

  private def read[A: JsonValueCodec](said: String): Either[String, A] =
    try Right(readFromString[A](said))
    catch case _: JsonReaderException => Left("the desk's answer could not be read")

  /** A code or an id as one segment of a path, whatever was typed. */
  private[cli] def segment(text: String): String =
    java.net.URLEncoder.encode(text, java.nio.charset.StandardCharsets.UTF_8).replace("+", "%20")
