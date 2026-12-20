package ankka.core

/**
 * An address range as the gateway's policies take one, `<address>/<prefix length>`, read from what
 * an installer or a member wrote: a range, or an address alone, which is the range holding only it.
 *
 * The control plane refuses a descriptor by it and the operator reads its own settings by it. The
 * operator compiles this same file, as it does `PlatformVariables`, so it imports nothing.
 *
 * Parsed by hand, and never by `java.net.InetAddress`, which looks a word that is not an address up
 * in DNS.
 */
private[ankka] object AddressRanges:

  val EveryAddress: Vector[String] = Vector("0.0.0.0/0", "::/0")

  /** The range in the form the gateway takes, or None when the text is not one. */
  def parse(text: String): Option[String] =
    text.trim.split("/", -1) match
      case Array(address)         => bits(address).map(n => s"$address/$n")
      case Array(address, length) =>
        for
          n    <- bits(address)
          size <- Option
            .when(length.nonEmpty && length.forall(isDigit))(length)
            .flatMap(_.toIntOption)
          if size <= n
        yield s"$address/$size"
      case _ => None

  /** A comma-separated list, blanks ignored: every range, or what is not one. */
  def list(text: String): Either[Vector[String], Vector[String]] =
    val items = text.split(",").toVector.map(_.trim).filter(_.nonEmpty)
    val bad   = items.filter(parse(_).isEmpty)
    if bad.nonEmpty then Left(bad) else Right(items.flatMap(parse).distinct)

  /** How many bits the address has: 32 for IPv4, 128 for IPv6, None when it is neither. */
  private def bits(address: String): Option[Int] =
    if isV4(address) then Some(32) else if isV6(address) then Some(128) else None

  private def isDigit(c: Char): Boolean = c >= '0' && c <= '9'

  private def isV4(address: String): Boolean =
    val parts = address.split("\\.", -1)
    parts.length == 4 && parts.forall(p =>
      p.nonEmpty && p.length <= 3 && p.forall(isDigit) && p.toInt <= 255 &&
        (p.length == 1 || p.head != '0')
    )

  private def isV6(address: String): Boolean =
    def groups(text: String): Option[Vector[String]] =
      if text.isEmpty then Some(Vector.empty)
      else
        val parts = text.split(":", -1).toVector
        Option.when(
          parts.forall(p =>
            p.nonEmpty && p.length <= 4 &&
              p.forall(c => isDigit(c) || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'))
          )
        )(parts)
    address.indexOf("::") match
      case -1 => groups(address).exists(_.size == 8)
      case at =>
        val (before, after) = (address.take(at), address.drop(at + 2))
        !after.contains("::") && !after.startsWith(":") &&
        groups(before).zip(groups(after)).exists((a, b) => a.size + b.size <= 7)
