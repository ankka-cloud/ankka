package ankka.cli

import ankka.controlplane.api.*

import java.io.{BufferedReader, PrintStream}
import java.time.temporal.ChronoUnit

/**
 * What `ankka leaves` does beyond one request (feature 073): the terms of a leave are shown before
 * it is given, and giving it is asked about, since it lets a service act as whoever answers.
 */
private[ankka] object LeavesCommand:

  /**
   * Text another party wrote, as itself and nothing more: a character that would move the cursor,
   * end the line or turn the text round is written as its code. The control plane refuses such text
   * too: what is printed here does not rest on that.
   */
  def plain(text: String): String =
    text.codePoints.toArray
      .map(c => if LeaveTerms.unprintable(c) then f"\\u{$c%x}" else Character.toString(c))
      .mkString

  /** What the person is shown before they answer: who acts, what it may do, for what, how long. */
  def terms(asked: LeaveAsked): String =
    val reach = asked.organizations match
      case _ if asked.services.nonEmpty => "nothing else; at those it can also read"
      case Some(named) => s"only the organizations ${named.map(plain).mkString(", ")}"
      case None        => "every organization you are a member of"
    // One line a service, under the word: each is somewhere the person lets something be changed.
    val allows = allowed(asked.allows, asked.services).mkString("\n           ")
    s"""Service '${plain(asked.service)}' of project '${plain(
        asked.project
      )}', in organization '${plain(
        asked.organization
      )}', asks to act as you.
       |  allows:  $allows
       |  reaches: $reach
       |  for:     ${plain(asked.reference).replaceAll("[\\s\\p{Z}]+", " ")}
       |  until:   ${asked.until.truncatedTo(
        ChronoUnit.SECONDS
      )}, or until you end it""".stripMargin

  /** What a leave allows, in lines: for one that allows changes, where, one service a line. */
  def allowed(allows: String, services: Vector[ServiceName] = Vector.empty): Vector[String] =
    allows match
      case "read"            => Vector("reading only; it changes nothing")
      case LeaveTerms.Change => services.map(s => s"changes at ${at(s)}")
      case other => Vector(s"${plain(other)} (this version does not know what that allows)")

  /** `core of instance`: a service a leave names, as every listing writes it. */
  def at(service: ServiceName): String = s"${plain(service.name)} of ${plain(service.project)}"

  /** What a leave allows, in a listing's one word. */
  def allowsWord(allows: String): String = allows match
    case "read"            => "read"
    case LeaveTerms.Change => "changes"
    case other             => s"${plain(other)} (not known to this version)"

  /** How a leave ended, to the person who gave it. */
  def ended(end: LeaveEnded): String = end.how match
    case LeaveEnd.Refused if end.of.contains(LeaveEnd.OfChanges) =>
      "by a refusal of leaves that allow changes"
    case LeaveEnd.ByService   => "by the service"
    case LeaveEnd.ByPerson    => "by you"
    case LeaveEnd.AtBound     => "at its bound"
    case LeaveEnd.WithService => "with its service"
    case LeaveEnd.Refused     => "by a refusal of acting for people"

  /**
   * Shows the terms, asks, and gives the leave. `yes` answers the question beforehand, for a
   * script. With nothing to read the answer from, nothing is given.
   */
  def give(
      client: ControlPlaneClient,
      code: String,
      yes: Boolean,
      input: => BufferedReader,
      output: PrintStream
  ): Option[LeaveView] =
    output.println(terms(client.leaveAsked(code)))
    val agreed = yes || {
      output.print("Give this leave? [y/N] ")
      output.flush()
      Option(input.readLine()).map(_.trim.toLowerCase) match
        case Some("y") | Some("yes") => true
        case Some(_)                 => false
        case None                    =>
          throw ApiError(0, "no leave was given: answer y, or add --yes to give it unasked")
    }
    Option.when(agreed)(client.giveLeave(code))
