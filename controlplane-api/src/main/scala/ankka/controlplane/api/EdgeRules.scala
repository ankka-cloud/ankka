package ankka.controlplane.api

import ankka.core.AddressRanges

/**
 * A service's protection at the installation's gateway (feature 070), as its descriptor states it.
 *
 * @param rateLimit
 *   for the whole service, in place of the installation's default
 * @param rules
 *   for the requests under a path, at most `EdgeRules.MaxRules`
 */
final case class EdgeSpec(
    rateLimit: Option[RequestLimit] = None,
    rules: Vector[EdgeRule] = Vector.empty
)

/**
 * How many requests one client address may send at once, given back evenly over the period:
 * `second`, `minute` or `hour`. A string, so an unknown period is a refusal that names the field.
 */
final case class RequestLimit(requests: Int, per: String):
  override def toString: String = s"$requests requests ${if per == "hour" then "an" else "a"} $per"

/**
 * One path rule: what holds for the requests under `path`, matched by whole path elements.
 *
 * `methods` and `allowFrom` are options because `[]` and nothing at all are different statements,
 * and the first is refused.
 *
 * @param methods
 *   which methods the rule's limit counts; every method when absent
 * @param rateLimit
 *   in place of the service's limit, for these requests
 * @param allowFrom
 *   the only address ranges these requests may come from, whatever their method
 */
final case class EdgeRule(
    path: String,
    methods: Option[Vector[String]] = None,
    rateLimit: Option[RequestLimit] = None,
    allowFrom: Option[Vector[String]] = None
)

/**
 * What holds for a service at the gateway, as a member is shown it.
 *
 * @param rateLimit
 *   the service's own limit, or the installation's when `default`. Every read of a service carries
 *   one; absent only inside the control plane, where the entity does not know the installation's
 * @param state
 *   `holding`, `pending` while the gateway has not accepted what the service states, `rejected`
 *   with the gateway's `reason`, or `not exposed`
 */
final case class EdgeStatus(
    rateLimit: Option[RequestLimit] = None,
    default: Boolean = false,
    rules: Vector[EdgeRule] = Vector.empty,
    state: String = EdgeStatus.Pending,
    reason: Option[String] = None
)

object EdgeStatus:
  val Holding: String    = "holding"
  val Pending: String    = "pending"
  val Rejected: String   = "rejected"
  val NotExposed: String = "not exposed"

/**
 * What a descriptor's `edge` object may say. The command line and the control plane both run
 * `problems`; `ceilingProblems` needs the installation's ceiling, which only the control plane has.
 */
object EdgeRules:

  val MaxRules: Int  = 16
  val MaxRanges: Int = 32

  /** The gateway's own limit on a route's path. */
  private val MaxPath = 1024

  /** Each period and how many seconds it is. */
  val Periods: Vector[(String, Int)] = Vector("second" -> 1, "minute" -> 60, "hour" -> 3600)

  val Methods: Vector[String] =
    Vector("GET", "HEAD", "POST", "PUT", "DELETE", "CONNECT", "OPTIONS", "TRACE", "PATCH")

  def problems(edge: EdgeSpec): Vector[String] =
    val nothing = Option.when(edge.rateLimit.isEmpty && edge.rules.isEmpty)(
      "edge: states neither a rateLimit nor a rule; leave it out for the installation's default"
    )
    val tooMany = Option.when(edge.rules.size > MaxRules)(
      s"edge.rules: ${edge.rules.size} path rules; a service has at most $MaxRules"
    )
    nothing.toVector ++
      edge.rateLimit.toVector.flatMap(limitProblems("edge.rateLimit", _)) ++
      tooMany ++
      edge.rules.zipWithIndex.flatMap((rule, i) => ruleProblems(s"edge.rules[$i]", rule)) ++
      repeated(edge.rules) ++ closedTwice(edge.rules)

  /** A path without the `/` a person may end it with: `/login/` and `/login` are one path. */
  def normalised(path: String): String =
    if path.length > 1 then path.stripSuffix("/") else path

  private def limitProblems(field: String, limit: RequestLimit): Vector[String] =
    Vector(
      Option.when(limit.requests < 1)(
        s"$field.requests: ${limit.requests} is not a number of requests; it is 1 or more"
      ),
      Option.when(!Periods.exists(_._1 == limit.per))(
        s"$field.per: '${limit.per}' is not a period; it is second, minute or hour"
      )
    ).flatten

  private def ruleProblems(field: String, rule: EdgeRule): Vector[String] =
    val states = Option.when(rule.rateLimit.isEmpty && rule.allowFrom.isEmpty)(
      s"$field: states neither a rateLimit nor allowFrom"
    )
    pathProblem(rule.path).map(p => s"$field.path: $p").toVector ++ states ++
      rule.rateLimit.toVector.flatMap(limitProblems(s"$field.rateLimit", _)) ++
      rule.methods.toVector.flatMap(
        methodProblems(s"$field.methods", _, rule.rateLimit.isDefined)
      ) ++
      rule.allowFrom.toVector.flatMap(rangeProblems(s"$field.allowFrom", _))

  private def pathProblem(path: String): Option[String] =
    val elements = path.split("/", -1).toVector.drop(1)
    if !path.startsWith("/") then Some(s"'$path' does not start with '/'")
    else if path.length > MaxPath then Some(s"a path is at most $MaxPath characters")
    else if !path.forall(c => c == '/' || isPathCharacter(c)) then
      Some(
        s"'$path' holds a character a path rule cannot: it is of letters, digits, '-', '.', '_', " +
          "'~' and '/'"
      )
    else if elements.dropRight(1).contains("") || elements.exists(e => e == "." || e == "..") then
      Some(s"'$path' holds an empty, '.' or '..' element")
    else None

  /**
   * The characters the gateway reads the same however a caller writes them (RFC 3986's unreserved
   * ones). It decodes `%61` before it compares and leaves `%40` as it is, where the service's
   * server reads both: a rule for `/@admin` would let `/%40admin` past, closed path and limit
   * alike.
   */
  private def isPathCharacter(c: Char): Boolean =
    (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') ||
      "-._~".indexOf(c.toInt) >= 0

  private def methodProblems(
      field: String,
      methods: Vector[String],
      limited: Boolean
  ): Vector[String] =
    Option
      .when(!limited)(
        s"$field: the methods a rateLimit counts, and the rule states none; allowFrom closes a " +
          "path to every method"
      )
      .toVector ++
      Option.when(methods.isEmpty)(s"$field: is empty; leave it out for every method") ++
      methods.distinct
        .filterNot(Methods.contains)
        .map(m => s"$field: '$m' is not a method; it is one of ${Methods.mkString(", ")}")

  private def rangeProblems(field: String, ranges: Vector[String]): Vector[String] =
    Option
      .when(ranges.isEmpty)(
        s"$field: is empty, which would admit nobody; name the ranges it admits"
      )
      .toVector ++
      Option.when(ranges.size > MaxRanges)(
        s"$field: ${ranges.size} ranges; a path rule has at most $MaxRanges"
      ) ++
      ranges
        .filter(AddressRanges.parse(_).isEmpty)
        .map(r => s"$field: '$r' is not a range")

  /** Two rules that would both count one request: one path, and a method in common. */
  private def repeated(rules: Vector[EdgeRule]): Vector[String] =
    def overlap(a: EdgeRule, b: EdgeRule) =
      normalised(a.path) == normalised(b.path) &&
        ((a.methods, b.methods) match
          case (Some(x), Some(y)) => x.exists(y.contains)
          case _                  => true)
    for
      (rule, j) <- rules.zipWithIndex
      i         <- rules.take(j).indexWhere(overlap(_, rule)) match
        case -1 => Vector.empty
        case at => Vector(at)
    yield s"edge.rules[$j]: '${rule.path}' already has a path rule (edge.rules[$i])"

  /**
   * Two rules that each close one path: a path is closed whatever the method, so their ranges would
   * be two answers to one question. Rules that share a method are refused above already.
   */
  private def closedTwice(rules: Vector[EdgeRule]): Vector[String] =
    rules.zipWithIndex
      .filter(_._1.allowFrom.isDefined)
      .groupBy((r, _) => normalised(r.path))
      .values
      .filter(same => same.size > 1 && repeated(same.map(_._1)).isEmpty)
      .flatMap(same => same.tail.map((r, j) => (r, j, same.head._2)))
      .toVector
      .sortBy(_._2)
      .map((r, j, i) =>
        s"edge.rules[$j].allowFrom: '${r.path}' is already closed by edge.rules[$i]; one rule names " +
          "every range a path admits"
      )

  /**
   * Each limit over the installation's ceiling, in either of two ways. Its rate, so an hour's or a
   * second's is held to the same one; and how many requests it is, since an address may send a
   * whole limit at once, and an hour's worth of the ceiling in one moment is what a ceiling is
   * there to stop.
   */
  def ceilingProblems(edge: EdgeSpec, ceilingPerMinute: Int): Vector[String] =
    val ceiling = s"the installation's ceiling of $ceilingPerMinute requests a minute"
    def problem(field: String, limit: RequestLimit): Option[String] =
      val seconds = Periods.collectFirst { case (period, s) if period == limit.per => s }
      if seconds.exists(s => limit.requests.toLong * 60 > ceilingPerMinute.toLong * s) then
        Some(s"$field of $limit is over $ceiling")
      else
        Option.when(seconds.isDefined && limit.requests > ceilingPerMinute)(
          s"$field of $limit lets an address send ${limit.requests} at once, which is over $ceiling"
        )
    (edge.rateLimit.map("edge.rateLimit" -> _).toVector ++
      edge.rules.zipWithIndex.flatMap((r, i) => r.rateLimit.map(s"edge.rules[$i].rateLimit" -> _)))
      .flatMap(problem(_, _))
