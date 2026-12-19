package ankka.operator

import ankka.crd.{
  BackupsStatus,
  DatabaseBackends,
  DatabaseHosts,
  Databases,
  LineStatus,
  ProjectDatabaseStatus
}
import ankka.operator.CloudRequests.Keys

import java.time.{Duration, Instant}
import scala.util.Try

/**
 * What a project's status says of a managed database host (feature 071, research R9): the facts the
 * cloud provider keeps current on the host's fulfilment, in the shapes feature 041 gave a project
 * database in the cluster. The operator holds no client of a cloud and no way into the host, so it
 * says what it was told, and says when it was last told.
 */
object ManagedBackups:

  /**
   * How old a report may be before it says the provider stopped reporting: three of the intervals
   * the contract gives a provider. Without it a provider that died after saying "on" would show a
   * project backed up for ever.
   */
  val Stale: Duration = Duration.ofMinutes(15)

  /**
   * What a host last answered, whatever generation it answered: a change asked of a host that is
   * being carried out does not make yesterday's base backup untrue. `None` before a first answer.
   */
  def facts(seen: Option[CloudObservation]): Option[Map[String, String]] =
    seen.flatMap(_.status).map(_.outputs).filter(_.contains(Keys.HostId))

  def line(line: String, outputs: Map[String, String], now: Instant): LineStatus =
    def said(key: String) = outputs.get(key).filter(_.nonEmpty)
    val reportedAt        = said(Keys.ReportedAt).flatMap(t => Try(Instant.parse(t)).toOption)
    val (phase, why)      =
      if !reportedAt.exists(at => !at.plus(Stale).isBefore(now)) then
        BackupStatus.Failing -> Some(
          reportedAt.fold("the cloud provider has never said when it reported")(at =>
            s"the cloud provider last reported at $at"
          )
        )
      else if !said(Keys.Backups).contains("on") then
        BackupStatus.Failing ->
          Some(said(Keys.BackupDetail).getOrElse("the cloud provider gave no reason"))
      else if said(Keys.LastBaseBackup).isEmpty then
        BackupStatus.NotBackedUp  -> Some("waiting for the first base backup")
      else BackupStatus.BackingUp -> None
    LineStatus(
      line = line,
      cluster = line,
      phase = phase,
      lastBaseBackup = said(Keys.LastBaseBackup),
      firstRestorable = said(Keys.FirstRestorable),
      lastRestorable = said(Keys.LastRestorable),
      archiveLagSeconds = said(Keys.ArchiveLagSeconds).flatMap(_.toDoubleOption),
      failing = why
    )

  /**
   * A project's backups on managed hosts: one line per host it is on. `target` goes on saying what
   * the installation's own backups are, which these do not depend on (FR-022).
   */
  def backups(lines: List[LineStatus], settings: Settings): BackupsStatus =
    BackupsStatus(
      target = if settings.backups.enabled then "object-store" else "none",
      lines = lines
    )

  /** The host the project is on: what was asked for, and beside it what the cloud provider made. */
  def database(
      own: Boolean,
      provisioned: Boolean,
      outputs: Option[Map[String, String]],
      replicasAsked: Int,
      detail: Option[String]
  ): ProjectDatabaseStatus =
    def number(key: String) = outputs.flatMap(_.get(key)).flatMap(_.toIntOption).getOrElse(0)
    ProjectDatabaseStatus(
      cluster = Databases.Line,
      instances = number(Keys.Instances),
      readyInstances = number(Keys.ReadyInstances),
      synchronous = outputs.flatMap(_.get(Keys.Synchronous)).contains("true"),
      // Where a project's database is, is settled when its first one is asked for, and only then.
      backend = Option.when(provisioned)(DatabaseBackends.Managed),
      host = Option.when(provisioned)(if own then DatabaseHosts.Own else DatabaseHosts.Shared),
      replicasAsked = Some(replicasAsked),
      detail = detail
    )
