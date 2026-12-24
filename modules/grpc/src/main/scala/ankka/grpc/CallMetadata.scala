package ankka.grpc

import ankka.http.{LocalCallers, LocalPrincipals}
import io.grpc.Metadata

import scala.jdk.CollectionConverters.*

/**
 * The names and values a caller sent with a call beside its request — what HTTP calls headers.
 *
 * Text keys only: a `-bin` key is binary and has no text to show. The keys a test names a local
 * caller and a local principal with are withheld, as the HTTP server withholds its headers, because
 * their values are this process's secret; the caller one names is `caller`.
 */
final class CallMetadata private[grpc] (entries: Vector[(String, String)]):

  /** The first value of `name`, compared case-insensitively. */
  def get(name: String): Option[String] =
    entries.collectFirst { case (key, value) if key.equalsIgnoreCase(name) => value }

  /** Every value of `name`, in the order sent. */
  def all(name: String): Vector[String] =
    entries.collect { case (key, value) if key.equalsIgnoreCase(name) => value }

  /** Every entry, in the order sent: what an ACL sees as a request's headers. */
  def toSeq: Vector[(String, String)] = entries

object CallMetadata:

  private val LocalCallerKey    = LocalCallers.Header.toLowerCase
  private val LocalPrincipalKey = LocalPrincipals.Header.toLowerCase
  private val Withheld          = Set(LocalCallerKey, LocalPrincipalKey)

  private[grpc] def of(headers: Metadata): CallMetadata =
    CallMetadata(
      headers
        .keys()
        .asScala
        .toVector
        .filterNot(key => key.endsWith(Metadata.BINARY_HEADER_SUFFIX) || Withheld(key))
        .flatMap { key =>
          headers
            .getAll(Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER))
            .asScala
            .map(key -> _)
        }
    )

  /** The local-caller key's value, when a test sent one; read only outside TLS. */
  private[grpc] def localCaller(headers: Metadata): Option[String] =
    Option(headers.get(Metadata.Key.of(LocalCallerKey, Metadata.ASCII_STRING_MARSHALLER)))

  /** The local-principal key's value, likewise. */
  private[grpc] def localPrincipal(headers: Metadata): Option[String] =
    Option(headers.get(Metadata.Key.of(LocalPrincipalKey, Metadata.ASCII_STRING_MARSHALLER)))
