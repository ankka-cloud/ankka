package ankka.http.openapi

import ankka.core.shape.ShapeOf
import ankka.http.FromQuery

import scala.compiletime.{summonFrom, summonInline}

/**
 * A query parameter a handler reads: its name, its `FromQuery` type, and whether it must be sent.
 */
final case class QueryParameter(name: String, kind: String, required: Boolean)

/** A header a handler reads: its name, its `FromQuery` type, and whether it must be sent. */
final case class HeaderParameter(name: String, kind: String, required: Boolean)

private[ankka] object HeaderParameter:
  /**
   * The headers an OpenAPI document may not describe as parameters: a reader ignores them, since
   * the content types and `security` say what they hold.
   */
  private val Said = Set("accept", "content-type", "authorization")

  def saidElsewhere(name: String): Boolean = Said(name.toLowerCase(java.util.Locale.ROOT))

/**
 * What a route declares about itself beyond its handler's types (feature 067): a summary, the shape
 * of a body or an answer whose type says none, answers by status, a stream's events, refusals,
 * query parameters, headers, that it needs a token, and route tags. Given to `described` around one
 * or more routes, or as an endpoint's `description` for all of its routes:
 *
 * {{{
 * described(_.summary("A player's messages").answers[Messages].refuses(404, "not found")
 *            .query[Int]("page")) {
 *   get("/{playerId}/messages") { (id: String) => ... }
 * }
 * }}}
 *
 * A description adds to what the route's types say and never changes what the route does.
 */
final class Description private (
    private[ankka] val summaries: Vector[String],
    private[ankka] val bodies: Vector[ShapeOf[?]],
    private[ankka] val answered: Vector[(Int, Option[ShapeOf[?]])],
    private[ankka] val refusals: Vector[(Int, String, Option[ShapeOf[?]])],
    private[ankka] val refusalShapes: Vector[ShapeOf[?]],
    private[ankka] val queries: Vector[QueryParameter],
    private[ankka] val tags: Vector[String],
    private[ankka] val answersCaller: Boolean,
    private[ankka] val streamed: Vector[ShapeOf[?]],
    private[ankka] val headers: Vector[HeaderParameter],
    private[ankka] val token: Boolean
):
  private def copy(
      summaries: Vector[String] = summaries,
      bodies: Vector[ShapeOf[?]] = bodies,
      answered: Vector[(Int, Option[ShapeOf[?]])] = answered,
      refusals: Vector[(Int, String, Option[ShapeOf[?]])] = refusals,
      refusalShapes: Vector[ShapeOf[?]] = refusalShapes,
      queries: Vector[QueryParameter] = queries,
      tags: Vector[String] = tags,
      answersCaller: Boolean = answersCaller,
      streamed: Vector[ShapeOf[?]] = streamed,
      headers: Vector[HeaderParameter] = headers,
      token: Boolean = token
  ): Description =
    Description(
      summaries,
      bodies,
      answered,
      refusals,
      refusalShapes,
      queries,
      tags,
      answersCaller,
      streamed,
      headers,
      token
    )

  /** One line saying what the route is for. */
  def summary(text: String): Description = copy(summaries = summaries :+ text)

  /** The body's shape, for a route whose body type says none (text, bytes). */
  def body[A](using shape: ShapeOf[A]): Description = copy(bodies = bodies :+ shape)

  /** The body's shape as JSON Schema. */
  def body(jsonSchema: String): Description = copy(bodies = bodies :+ ShapeOf.of(jsonSchema))

  /** The `200` answer's shape. */
  def answers[A](using shape: ShapeOf[A]): Description = answering(200, Some(shape))

  /**
   * An answer by status: `answers[Receipt](201)` with the type's shape, `answers(204)` with no
   * body. One method rather than two overloads, which Scala cannot tell apart when no type is
   * given.
   */
  inline def answers[A](status: Int): Description =
    answering(status, Description.shapeIfNamed[A])

  private[ankka] def answering(status: Int, shape: Option[ShapeOf[?]]): Description =
    copy(answered = answered :+ (status -> shape))

  /** An answer by status, its shape as JSON Schema. */
  def answers(status: Int, jsonSchema: String): Description =
    copy(answered = answered :+ (status -> Some(ShapeOf.of(jsonSchema))))

  /**
   * The shape of each event's data, for a route that answers a stream of server-sent events. Events
   * of several shapes are one sealed type.
   */
  def streams[A](using shape: ShapeOf[A]): Description = copy(streamed = streamed :+ shape)

  /** The shape of each event's data as JSON Schema. */
  def streams(jsonSchema: String): Description =
    copy(streamed = streamed :+ ShapeOf.of(jsonSchema))

  /**
   * A refusal: `refuses[Refusal](403, "wrong brand")` with a shape of its own, `refuses(404, "not
   * found")` with the endpoint's refusal shape, else the platform's. One method, as for `answers`.
   */
  inline def refuses[A](status: Int, reason: String): Description =
    refusing(status, reason, Description.shapeIfNamed[A])

  private[ankka] def refusing(status: Int, reason: String, shape: Option[ShapeOf[?]]): Description =
    copy(refusals = refusals :+ (status, reason, shape))

  /** The shape of every refusal that names none. */
  def refusalShape[A](using shape: ShapeOf[A]): Description =
    copy(refusalShapes = refusalShapes :+ shape)

  /** A query parameter the handler reads, which may be left out. */
  def query[A](name: String)(using from: FromQuery[A]): Description =
    copy(queries = queries :+ QueryParameter(name, from.name, required = false))

  /** A query parameter the handler reads, which must be sent. */
  def queryRequired[A](name: String)(using from: FromQuery[A]): Description =
    copy(queries = queries :+ QueryParameter(name, from.name, required = true))

  /** A query parameter by its kind's name, for a language whose types are not Scala's. */
  private[ankka] def querying(parameter: QueryParameter): Description =
    copy(queries = queries :+ parameter)

  /** A header the handler reads, which may be left out. */
  def header[A](name: String)(using from: FromQuery[A]): Description =
    copy(headers = headers :+ HeaderParameter(name, from.name, required = false))

  /** A header the handler reads, which must be sent. */
  def headerRequired[A](name: String)(using from: FromQuery[A]): Description =
    copy(headers = headers :+ HeaderParameter(name, from.name, required = true))

  /** A header by its kind's name, for a language whose types are not Scala's. */
  private[ankka] def reading(header: HeaderParameter): Description =
    copy(headers = headers :+ header)

  /**
   * The route needs a bearer token, for an ACL that asks for one in a function of its own, which
   * the document cannot read. It only says so: the ACL still decides who is let in, and an ACL that
   * allows all contradicts it.
   */
  def needsToken: Description = copy(token = true)

  /** Route tags, by which a document is written for some of a service's routes. */
  def tag(name: String, more: String*): Description = copy(tags = tags ++ (name +: more))

  /**
   * The route answers for its caller: what it returns is the business of the person who asked, so a
   * reader acting for somebody else cannot take the answer as being about anyone but them (feature
   * 073). Written in the document as `x-ankka-answers-for-caller`; it changes nothing the route
   * does.
   */
  def answersForCaller: Description = copy(answersCaller = true)

  /** This description, then `inner`'s: lists append, so two of a single field are both kept. */
  private[ankka] def andThen(inner: Description): Description =
    Description(
      summaries ++ inner.summaries,
      bodies ++ inner.bodies,
      answered ++ inner.answered,
      refusals ++ inner.refusals,
      refusalShapes ++ inner.refusalShapes,
      queries ++ inner.queries,
      tags ++ inner.tags,
      answersCaller || inner.answersCaller,
      streamed ++ inner.streamed,
      headers ++ inner.headers,
      token || inner.token
    )

  /**
   * Whether it says something only one route may: a summary, a body shape, an answer or a stream's
   * events.
   */
  private[ankka] def namesOneRoute: Boolean =
    summaries.nonEmpty || bodies.nonEmpty || answered.nonEmpty || streamed.nonEmpty

object Description:

  /**
   * The shape of `A` when the caller named a type, `None` when it named none: a type parameter left
   * out is inferred as `Any` (and `Nothing` is no type a body has), and a type named without a
   * shape is a compile error naming `ShapeOf`.
   */
  private[openapi] inline def shapeIfNamed[A]: Option[ShapeOf[?]] =
    summonFrom {
      case _: (A =:= Any)     => None
      case _: (A =:= Nothing) => None
      case _                  => Some(summonInline[ShapeOf[A]])
    }

  /** A description that says nothing. */
  val none: Description =
    Description(
      Vector.empty,
      Vector.empty,
      Vector.empty,
      Vector.empty,
      Vector.empty,
      Vector.empty,
      Vector.empty,
      false,
      Vector.empty,
      Vector.empty,
      false
    )
