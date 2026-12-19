package ankka.crd

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest

/**
 * Every name a managed database derives (feature 071): the database and the role that owns it, the
 * cloud requests that ask for them, and the Secrets and the ConfigMap a service reads them from.
 *
 * Here for the reason `Buckets` and `Recovery` are: the control plane refuses a Secret's name and
 * names a restore, the operator renders the requests, and neither may derive one the other does
 * not.
 *
 * A '''line''' is a line of history, as 041 says: `ankka-db` for the database host a project began
 * on, shared or its own, and `ankka-db-r<minute>` for a restore's. What is asked of a host carries
 * the line's suffix, so a service switched to a restore has two of each and neither is written
 * over.
 */
object Databases:

  /** The line of history a project's first database host is on. */
  val Line: String = Recovery.ProjectDatabase

  /**
   * The longest a database's name may be. Postgres cuts an identifier at 63 bytes without saying
   * so; the rest is room for what a provider adds for a login of its own (`_g<generation>`), which
   * cut would be the owner's name.
   */
  val MaxName: Int = 55

  /** 130 bits: a name on the shared host is what keeps two projects' data apart. */
  private val DigestLength = 26
  private val Base32       = "abcdefghijklmnopqrstuvwxyz234567"

  /**
   * The database's name, and its owning role's: `<project>_<service>`, each `-` an `_`. A shared
   * host holds every project's, so two pairs must never share one: a name in which a hyphen became
   * an underscore (`a-b` in `c`, `b` in `c-a`), or that had to be cut, ends in a digest of the two.
   * A member chooses both names, so the digest is too long to search for a second pair of, and is
   * joined by two underscores, which a name with no digest never holds: otherwise a service named
   * as another's digest, in a project named as the start of its name, would be given its database.
   * `pg_` begins a role's name Postgres keeps for itself.
   */
  def name(projectId: String, serviceName: String): String =
    val joined   = s"${projectId}_$serviceName".replace('-', '_')
    val reserved = joined.startsWith("pg_")
    val whole    = if reserved then s"p_$joined" else joined
    if !reserved && whole.length <= MaxName && !s"$projectId$serviceName".contains('-') then whole
    else s"${whole.take(MaxName - DigestLength - 2)}__${digest(projectId, serviceName)}"

  private def digest(projectId: String, serviceName: String): String =
    val bytes =
      MessageDigest.getInstance("SHA-256").digest(s"$projectId.$serviceName".getBytes(UTF_8))
    val bits = BigInt(1, bytes) >> (256 - DigestLength * 5)
    (DigestLength - 1 to 0 by -1).map(i => Base32(((bits >> (i * 5)) & 31).toInt)).mkString

  /** What a line adds to a name: nothing for the first, `-r<minute>` or `-x<minute>` after. */
  def suffix(line: String): String = line.stripPrefix(Line)

  /** A database host request's suffix on its project, or on the platform for the shared host. */
  def hostRequest(line: String): String = s"database-host${suffix(line)}"

  /** The request for the shared database host, or for a restore of it. */
  def sharedHostRequest(line: String): String = s"${Buckets.PlatformProject}.${hostRequest(line)}"

  /** The request for a project's own host, its restore or its rehearsal. */
  def projectHostRequest(projectId: String, line: String): String =
    s"$projectId.${hostRequest(line)}"

  /** A service's database request's suffix on the service. */
  def databaseRequest(line: String): String = s"database${suffix(line)}"

  /** A service's database credential request's suffix on the service. */
  def credentialRequest(line: String): String = s"database-credential${suffix(line)}"

  /** The request's suffix, on the project, for the login a restore is verified with. */
  def verifyRequest(line: String): String = s"database-verify-$line"

  /** Where the cloud provider writes a service's login on a line: the user and the password. */
  def loginSecret(serviceName: String, line: String): String =
    s"$serviceName-db-login${suffix(line)}"

  /**
   * Where the cloud provider writes the login a restore is verified with. The dot is what no
   * service's name can hold, so no service's own login is ever this Secret.
   */
  def verifySecret(line: String): String = s"platform.verify-db-login${suffix(line)}"

  /** The ConfigMap holding what a line's host's certificate is checked against, as `ca.crt`. */
  def authorityConfigMap(line: String): String = s"ankka-db-authority-$line"

  /** The Job that counts what a restore's databases hold. */
  def verifyJob(line: String): String = s"ankka-db-verify-$line"
