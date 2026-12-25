package ankka.cli

import ankka.controlplane.api.{LeaveAsked, LeaveEnd, LeaveTerms, LeaveView}

import java.io.{BufferedReader, PrintStream}
import java.time.temporal.ChronoUnit

/**
 * What `ankka leaves` does beyond one request (feature 073): the terms of a leave are shown before
 * it is given, and giving it is asked about, since it lets a service act as whoever answers.
 */
private[cli] object LeavesCommand:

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
      case Some(named) => s"only the organizations ${named.map(plain).mkString(", ")}"
      case None        => "every organization you are a member of"
    s"""Service '${plain(asked.service)}' of project '${plain(
        asked.project
      )}', in organization '${plain(
        asked.organization
      )}', asks to act as you.
       |  allows:  ${allowed(asked.allows)}
       |  reaches: $reach
       |  for:     ${plain(asked.reference)}
       |  until:   ${asked.until.truncatedTo(
        ChronoUnit.SECONDS
      )}, or until you end it""".stripMargin

  def allowed(allows: String): String = allows match
    case "read" => "reading only; it changes nothing"
    case other  => plain(other)

  /** How a leave ended, to the person who gave it. */
  def ended(how: LeaveEnd): String = how match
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
