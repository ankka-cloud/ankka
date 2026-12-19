package ankka.controlplane.api

import ankka.controlplane.BackupViews
import ankka.controlplane.api.Wire.given
import ankka.controlplane.application.{
  ProjectEntity,
  ProjectRows,
  ServiceEntity,
  ServiceRows,
  SharedHostEntity
}
import ankka.controlplane.auth.Authorization
import ankka.controlplane.deploy.ProjectTopicsReader
import ankka.controlplane.domain.{
  RecordDatabaseSwitch,
  RequestRestore,
  ServiceKey,
  SharedHost,
  SharedRestore,
  SwitchDatabase
}
import ankka.core.{CommandError, EntityId, ErrorCode}
import ankka.crd.AnkkaProjectStatus
import ankka.http.*
import ankka.runtime.SqlFragment
import ankka.runtime.SqlSyntax.{jsonText, sql}

import org.slf4j.LoggerFactory

import java.time.Instant
import scala.util.Try
import scala.util.control.NonFatal

/**
 * The shared database host's restore (feature 071, research R20): a platform administrator's alone,
 * because the cloud restores a host as a whole and every project on it goes back together.
 *
 * Asked once and recorded on the installation, then on every project whose database is on the
 * shared host, each of which restores as a project with a host of its own does: the operator asks
 * the cloud provider for one host whichever sees it first, and checks each project's databases in
 * it. A project with a host of its own is never touched.
 */
final class InstallationDatabaseEndpoint(
    clients: EndpointClients,
    val acl: Acl,
    /** What the operator last reported of each project: which host it is on, and its restores. */
    reader: Option[ProjectTopicsReader],
    clock: java.time.Clock = java.time.Clock.systemUTC()
) extends HttpEndpoint("/installation/database"):

  private val log      = LoggerFactory.getLogger(classOf[InstallationDatabaseEndpoint])
  private val authz    = Authorization(clients, clock)
  private val projects = clients.viewClient.forView(ProjectRows)
  private val services = clients.viewClient.forView(ServiceRows)

  private def host = clients.componentClient.forEventSourcedEntity(SharedHostEntity.Id)
  private def project(id: String) = clients.componentClient.forEventSourcedEntity(EntityId(id))

  /**
   * What the operator last reported of a project. One that cannot be read is an answer of its own:
   * taken for a project not on the shared host it would be left out of a restore, or left behind by
   * a switch, with nobody told.
   */
  private def reported(projectId: String): Option[AnkkaProjectStatus] =
    reader.flatMap(r =>
      try r.topicStatus(projectId)
      catch
        case NonFatal(failure) =>
          log.warn(s"the status of the project $projectId could not be read", failure)
          throw CommandError(
            s"the status of the project $projectId could not be read, so which projects are on " +
              "the shared database host is not known; ask again",
            ErrorCode.Unavailable
          )
    )

  /** What was reported of each project on the shared host, by its id. */
  private type Reports = Vector[(String, AnkkaProjectStatus)]

  /**
   * Every project whose database is on the shared host now, with what was reported of it. Read once
   * for a request, before it writes anything: a read that fails then has moved nothing.
   */
  private def onSharedHost: Reports =
    projects
      .ordered(SqlFragment.empty, order = jsonText("name"))
      .map(_.id)
      .flatMap(id => reported(id).map(id -> _))
      .filter((_, status) =>
        status.database.exists(d => d.backend.contains("managed") && d.host.contains("shared"))
      )

  /** Restores the shared host to a moment: a host beside it, which changes nothing in it. */
  postBody("/restores") { (request: SharedRestoreRequest) =>
    val by       = authz.administrator(principal)
    val record   = host.call(SharedHostEntity.get).invoke()
    val affected = onSharedHost
    if affected.isEmpty then
      throw CommandError(
        "no project's database is on the shared database host",
        ErrorCode.Conflict
      )
    record.restores
      .map(view(_, record, affected))
      .find(_.phase == "Restoring")
      .foreach(running =>
        throw CommandError(
          s"a restore of the shared database host is in progress: ${running.name}",
          ErrorCode.Conflict
        )
      )
    // Every project on the host reports the same one: any of them says which moments it can reach.
    val line = affected.flatMap(_._2.backups).flatMap(_.lines).find(_.line == record.line)
    def instant(text: Option[String]) = text.flatMap(t => Try(Instant.parse(t)).toOption)
    val earliest                      = line.flatMap(l => instant(l.firstRestorable))
    val latest                        = line.flatMap(l => instant(l.lastRestorable))
    if earliest.forall(request.targetTime.isBefore) || latest.forall(request.targetTime.isAfter)
    then
      throw CommandError(
        "the shared database host can be restored between " +
          s"${earliest.fold("no moment yet")(_.toString)} and ${latest.fold("no moment yet")(_.toString)}",
        ErrorCode.BadRequest
      )
    val name = ankka.crd.Recovery.restoreName(clock.instant())
    val ask  = RequestRestore(name, record.line, request.targetTime, shared = true)
    host.call(SharedHostEntity.requestRestore).withMetadata(by).invoke(ask): Unit
    affected.foreach((id, _) =>
      project(id).call(ProjectEntity.requestRestore).withMetadata(by).invoke(ask): Unit
    )
    find(name, affected)
  }

  get("/restores") { () =>
    authz.administrator(principal): Unit
    val record = host.call(SharedHostEntity.get).invoke()
    val shared = onSharedHost
    record.restores.map(view(_, record, shared))
  }

  get("/restores/{name}") { (name: String) =>
    authz.administrator(principal): Unit
    find(name, onSharedHost)
  }

  /**
   * Switches every service of every project on the shared host to a checked restore of it, or back
   * to the host it left. Each is the switch a service of a project's own makes: a rolling update
   * and a line of history. What cannot move is left where it is and named, with why.
   */
  postBody("/switch") { (request: SharedSwitchRequest) =>
    val by     = authz.administrator(principal)
    val to     = request.to.trim
    val target = Option.when(to != DatabaseSetting.SharedHost)(to)
    val record = host.call(SharedHostEntity.get).invoke()
    val shared = onSharedHost
    val moving = shared.map((id, status) => id -> provisionedServices(id, status)).toMap
    target.foreach { name =>
      val restore = record.restores
        .find(_.name == name)
        .map(view(_, record, shared))
        .getOrElse(
          throw CommandError(
            s"$name is not a restore of the shared database host",
            ErrorCode.BadRequest
          )
        )
      if restore.phase != "Verified" && restore.phase != "InUse" then
        throw CommandError(
          s"the restore $name is ${restore.phase}; only a verified restore can be switched to",
          ErrorCode.Conflict
        )
    }
    val outcomes = shared.map { (id, status) =>
      val held = target.map(name => status.restores.find(_.name == name))
      held match
        case Some(None) =>
          id -> Vector(
            NotSwitched(
              id,
              None,
              "the project's first database was made after the restore was asked for"
            )
          )
        // One project's check that failed is that project's: it stays where its data is known to be,
        // and does not hold back every other project's recovery.
        case Some(Some(restore)) if restore.phase == "Failed" =>
          id -> Vector(
            NotSwitched(
              id,
              None,
              s"the restore failed for it${restore.detail.fold("")(d => s": $d")}"
            )
          )
        case _ =>
          val present = held.flatten.map(_.services.filter(_.present).map(_.name).toSet)
          id -> moving(id).flatMap { service =>
            if present.exists(!_(service)) then
              Some(
                NotSwitched(
                  id,
                  Some(service),
                  s"$service had no database at ${held.flatten.fold("")(_.targetTime)}"
                )
              )
            else
              try
                clients.componentClient
                  .forEventSourcedEntity(EntityId(ServiceKey(id, service).id))
                  .call(ServiceEntity.switchDatabase)
                  .withMetadata(by)
                  .invoke(SwitchDatabase(target)): Unit
                None
              catch
                case refused: CommandError =>
                  Some(NotSwitched(id, Some(service), refused.getMessage))
          }
    }
    val line = target.getOrElse(SharedHost.First)
    host.call(SharedHostEntity.switched).withMetadata(by).invoke(line): Unit
    // A project whose every service stayed was not switched, whatever was asked.
    val switched = outcomes.collect {
      case (id, left) if left.isEmpty || moving(id).size > left.size => id
    }
    switched.foreach { id =>
      project(id)
        .call(ProjectEntity.recordDatabaseSwitch)
        .withMetadata(by)
        .invoke(RecordDatabaseSwitch(record.line, line)): Unit
    }
    SharedSwitched(to, switched, outcomes.flatMap(_._2))
  }

  /** The project's services with a database of the platform's. */
  private def provisionedServices(projectId: String, status: AnkkaProjectStatus): Vector[String] =
    status.clusters.toVector.flatMap(_.services).distinct match
      case Vector() =>
        services
          .ordered(jsonText("projectId") ++ sql" = $projectId", order = jsonText("name"))
          .filter(_.database.exists(Set("Provisioned", "Recovered")))
          .map(_.name)
      case reportedOnes => reportedOnes.sorted

  private def find(name: String, shared: Reports): SharedRestoreView =
    val record = host.call(SharedHostEntity.get).invoke()
    record.restores
      .find(_.name == name)
      .map(view(_, record, shared))
      .getOrElse(
        throw CommandError(
          s"the shared database host has no restore named $name",
          ErrorCode.NotFound
        )
      )

  /** A restore as the projects it is of report it, with who moved them to it or from it. */
  private def view(
      restore: SharedRestore,
      record: SharedHost,
      shared: Reports
  ): SharedRestoreView =
    val each = shared.flatMap { (id, status) =>
      val recorded = project(id).call(ProjectEntity.restores).invoke().filter(_._1 == restore.name)
      BackupViews
        .restoreViews(recorded, Some(status))
        .headOption
        .map(r => id -> r)
    }
    val phases = each.map(_._2.phase).toSet
    val phase  =
      if phases("Restoring") then "Restoring"
      else if phases("InUse") then "InUse"
      // Verified for some is enough to switch them: each project says how its own check ended.
      else if phases("Verified") then "Verified"
      // Failed for every project, or none of them is there any more: it will never be more than
      // this, and it must not hold back the next one.
      else "Failed"
    SharedRestoreView(
      name = restore.name,
      moment = restore.targetTime,
      phase = phase,
      requestedBy = restore.requestedBy.flatMap(a => a.display.orElse(Some(a.subject))),
      requestedAt = restore.requestedAt,
      reachedAt = each.flatMap(_._2.reachedAt).minOption,
      projects = each.map((id, r) => SharedRestoreProject(id, r.phase, r.services, r.detail)),
      switches = record.switches
        .filter(s => s.from == restore.name || s.to == restore.name)
        .map(s =>
          SharedSwitchRecord(
            s.from,
            s.to,
            s.by.flatMap(a => a.display.orElse(Some(a.subject))),
            s.at
          )
        )
    )
