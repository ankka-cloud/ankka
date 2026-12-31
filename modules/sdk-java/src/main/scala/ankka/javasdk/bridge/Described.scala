package ankka.javasdk.bridge

import ankka.core.shape.ShapeOf
import ankka.http.openapi.{Description, HeaderParameter, QueryParameter}
import ankka.javasdk.annotations
import ankka.javasdk.spi.RouteRegistrar

import java.lang.reflect.AnnotatedElement

/**
 * A Java endpoint's or handler's OpenAPI annotations as the `Description` a Scala route is given
 * (feature 067): what `described` says in Scala, said by `@Summary`, `@BodyShape`, `@Answers`,
 * `@EventShape`, `@Refuses`, `@RefusalShape`, `@ReadsQuery`, `@ReadsHeader`, `@NeedsToken`, `@Tag`
 * and `@AnswersForCaller`. A class gives every route of its endpoint what it says, before the
 * method's own.
 */
private[bridge] object Described:

  /** What `element`'s annotations say, or every problem with them, each a sentence. */
  def of(element: AnnotatedElement): Either[Vector[String], Description] =
    val problems = Vector.newBuilder[String]
    var d        = Description.none

    def shape(c: Class[?], what: String): Option[ShapeOf[?]] =
      Shapes.of(c) match
        case Right(s)  => Some(s)
        case Left(why) =>
          problems += s"$what names ${c.getSimpleName}, which has no shape: $why"
          None

    def named(c: Class[?]): Boolean = c != classOf[Void] && c != java.lang.Void.TYPE

    Option(element.getAnnotation(classOf[annotations.Summary])).foreach(s => d = d.summary(s.value))
    Option(element.getAnnotation(classOf[annotations.BodyShape])).foreach { b =>
      (named(b.value), b.schema.nonEmpty) match
        case (true, true) => problems += "@BodyShape names both a type and a schema; name one"
        case (true, _)    => shape(b.value, "@BodyShape").foreach(s => d = d.body(using any(s)))
        case (_, true)    => d = d.body(b.schema)
        case _            => problems += "@BodyShape names neither a type nor a schema"
    }
    element.getAnnotationsByType(classOf[annotations.Answers]).foreach { a =>
      (named(a.shape), a.schema.nonEmpty) match
        case (true, true) =>
          problems += s"@Answers(status = ${a.status}) names both a shape and a schema; name one"
        case (true, _) =>
          shape(a.shape, s"@Answers(status = ${a.status})")
            .foreach(s => d = d.answering(a.status, Some(s)))
        case (_, true) => d = d.answers(a.status, a.schema)
        case _         => d = d.answering(a.status, None)
    }
    element.getAnnotationsByType(classOf[annotations.Refuses]).foreach { r =>
      val own =
        if named(r.shape) then shape(r.shape, s"@Refuses(status = ${r.status})") else None
      d = d.refusing(r.status, r.reason, own)
    }
    Option(element.getAnnotation(classOf[annotations.RefusalShape])).foreach(r =>
      shape(r.value, "@RefusalShape").foreach(s => d = d.refusalShape(using any(s)))
    )
    element.getAnnotationsByType(classOf[annotations.ReadsQuery]).foreach { q =>
      kindOf(q.`type`) match
        case Some(kind) => d = d.querying(QueryParameter(q.name, kind, q.required))
        case None       =>
          problems += s"@ReadsQuery(\"${q.name}\") is read as ${q.`type`.getSimpleName}, which a " +
            "query cannot hold: String, Integer, Long, Double, Boolean or UUID"
    }
    element.getAnnotationsByType(classOf[annotations.ReadsHeader]).foreach { h =>
      kindOf(h.`type`) match
        case Some(kind) => d = d.reading(HeaderParameter(h.name, kind, h.required))
        case None       =>
          problems += s"@ReadsHeader(\"${h.name}\") is read as ${h.`type`.getSimpleName}, which a " +
            "header cannot hold: String, Integer, Long, Double, Boolean or UUID"
    }
    Option(element.getAnnotation(classOf[annotations.EventShape])).foreach { e =>
      (named(e.value), e.schema.nonEmpty) match
        case (true, true) => problems += "@EventShape names both a type and a schema; name one"
        case (true, _)    => shape(e.value, "@EventShape").foreach(s => d = d.streams(using any(s)))
        case (_, true)    => d = d.streams(e.schema)
        case _            => problems += "@EventShape names neither a type nor a schema"
    }
    if element.isAnnotationPresent(classOf[annotations.NeedsToken]) then d = d.needsToken
    Option(element.getAnnotation(classOf[annotations.Tag])).foreach { t =>
      t.value.toList match
        case first :: more => d = d.tag(first, more*)
        case Nil           => problems += "@Tag names no tag"
    }
    if element.isAnnotationPresent(classOf[annotations.AnswersForCaller]) then
      d = d.answersForCaller
    val found = problems.result()
    if found.nonEmpty then Left(found) else Right(d)

  /** What one scope of routes declared in code says, or every problem with it. */
  def of(scope: RouteRegistrar.Description): Either[Vector[String], Description] =
    val problems                                                         = Vector.newBuilder[String]
    def shape(s: RouteRegistrar.Shape, what: String): Option[ShapeOf[?]] =
      (Option(s.`type`), Option(s.schema)) match
        case (Some(_), Some(_)) =>
          problems += s"$what names both a type and a schema; name one"
          None
        case (Some(t), None) =>
          Shapes.of(t) match
            case Right(found) => Some(found)
            case Left(why)    =>
              problems += s"$what names ${t.getTypeName}, which has no shape: $why"
              None
        case (None, Some(schema)) => Some(ShapeOf.of(schema))
        case (None, None)         =>
          problems += s"$what names neither a type nor a schema"
          None
    var d = Description.none
    scope.summaries.forEach(s => d = d.summary(s))
    scope.bodies.forEach(b => shape(b, "body").foreach(s => d = d.body(using any(s))))
    scope.answers.forEach(a =>
      d = d.answering(a.status, Option(a.shape).flatMap(shape(_, s"answers(${a.status})")))
    )
    scope.refusals.forEach(r =>
      d = d.refusing(r.status, r.reason, Option(r.shape).flatMap(shape(_, s"refuses(${r.status})")))
    )
    scope.refusalShapes.forEach(r =>
      shape(r, "refusalShape").foreach(s => d = d.refusalShape(using any(s)))
    )
    scope.queries.forEach(q =>
      kindOf(q.`type`) match
        case Some(kind) => d = d.querying(QueryParameter(q.name, kind, q.required))
        case None       =>
          problems += s"query(\"${q.name}\") is read as ${q.`type`.getSimpleName}, which a " +
            "query cannot hold: String, Integer, Long, Double, Boolean or UUID"
    )
    scope.headers.forEach(h =>
      kindOf(h.`type`) match
        case Some(kind) => d = d.reading(HeaderParameter(h.name, kind, h.required))
        case None       =>
          problems += s"header(\"${h.name}\") is read as ${h.`type`.getSimpleName}, which a " +
            "header cannot hold: String, Integer, Long, Double, Boolean or UUID"
    )
    if scope.needsToken then d = d.needsToken
    scope.tags.forEach(t => d = d.tag(t))
    if scope.answersForCaller then d = d.answersForCaller
    val found = problems.result()
    if found.nonEmpty then Left(found) else Right(d)

  /**
   * The document's name for a path or query parameter's Java type: as Scala's `FromPath` names
   * them, and `double` for a `Double`; an enum's constants are text.
   */
  def kindOf(c: Class[?]): Option[String] =
    if c == classOf[String] || c.isEnum then Some("string")
    else if c == classOf[Int] || c == classOf[Integer] then Some("int")
    else if c == classOf[Long] || c == classOf[java.lang.Long] then Some("long")
    else if c == classOf[Boolean] || c == classOf[java.lang.Boolean] then Some("boolean")
    else if c == classOf[Double] || c == classOf[java.lang.Double] then Some("double")
    else if c == classOf[java.util.UUID] then Some("uuid")
    else None

  /**
   * Whether a service acting for a person may read here, whether it is refused (feature 073), and
   * whether it may change (feature 074).
   */
  def marks(element: AnnotatedElement): Marks =
    Marks(
      element.isAnnotationPresent(classOf[annotations.OnlyReads]),
      element.isAnnotationPresent(classOf[annotations.RefusesActingServices]),
      element.isAnnotationPresent(classOf[annotations.ChangesForPerson])
    )

  private def any(s: ShapeOf[?]): ShapeOf[Any] = s.asInstanceOf[ShapeOf[Any]]

/**
 * `@OnlyReads`, `@RefusesActingServices` and `@ChangesForPerson`, as a class or one of its routes
 * says them.
 */
private[ankka] final case class Marks(
    onlyReads: Boolean,
    refusesActing: Boolean,
    changes: Boolean
):

  /** These on a class, and `route`'s own: a route has a mark when either says it. */
  def and(route: Marks): Marks =
    Marks(
      onlyReads || route.onlyReads,
      refusesActing || route.refusesActing,
      changes || route.changes
    )

private[ankka] object Marks:
  val none: Marks = Marks(false, false, false)
