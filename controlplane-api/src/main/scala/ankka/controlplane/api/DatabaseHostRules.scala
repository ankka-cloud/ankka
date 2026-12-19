package ankka.controlplane.api

/**
 * What an installation lets a project ask of its database, and where the project's is (feature 071,
 * contracts/control-plane.md): everything the refusals are decided from, read by the endpoint.
 */
final case class DatabaseHostFacts(
    /** The installation has a cloud provider. */
    cloud: Boolean,
    /** The installation makes new project databases in the cloud account. */
    managed: Boolean,
    /** The installation lets a project have a host of its own. */
    ownHosts: Boolean,
    /** Where the project's database was made, as the operator last reported; none before it. */
    backend: Option[String],
    /** The managed host it is on, as the operator last reported. */
    hostInUse: Option[String]
):
  /** The project's database is managed, or will be. */
  def projectManaged: Boolean = backend.fold(managed)(_ == "managed")

  /** The project is, or will be, on the shared host when it asks for `host`. */
  def onShared(host: Option[String]): Boolean =
    projectManaged && !hostInUse.orElse(host).contains(DatabaseSetting.OwnHost)

/** Why what a project asks of its database is refused: of whom, or because of where it is. */
enum DatabaseRefusal(val message: String):
  case NotAllowed(why: String) extends DatabaseRefusal(why)
  case CannotBe(why: String)   extends DatabaseRefusal(why)

/** The rules, in the contract's order: the first that applies is the one said. */
object DatabaseHostRules:

  val OwnHostChoice: String = "a database host of its own"
  val NeedsManaged: String  =
    "a database host of a project's own needs the managed database backend, and this " +
      "installation's project databases are made in the cluster"
  val OnlyShared: String =
    "this installation allows only the shared database host"
  val OwnersOnly: String =
    "only an owner of the organization may ask for a database host, its class, replicas or a " +
      "longer retention window: each is billed in the cloud account"
  val CannotMove: String =
    "a project database cannot be moved: its database host is chosen before its first database"
  val SharedReplicas: String =
    "the shared database host runs the replicas the installation asks for; a project asks for its " +
      "own on a database host of its own"
  val SharedRetention: String =
    "the shared database host keeps the retention window of the installation; a project asks for " +
      "its own on a database host of its own"

  /** The cloud providers that could make a host, as a refusal names them. */
  private def providers: String =
    ankka.core.PlatformVariables.CloudProviders.toVector.sorted.mkString(" or ")

  def refusal(
      asked: DatabaseSetting,
      current: DatabaseSetting,
      facts: DatabaseHostFacts,
      owner: Boolean
  ): Option[DatabaseRefusal] =
    import DatabaseRefusal.*
    // A host the project already has is not asked for again by naming it in a later setting.
    val asksForOwn  = asked.wantsOwnHost && !facts.hostInUse.contains(DatabaseSetting.OwnHost)
    val hostChanged =
      asked.host.getOrElse(DatabaseSetting.SharedHost) !=
        facts.hostInUse.orElse(current.host).getOrElse(DatabaseSetting.SharedHost) ||
        asked.hostClass != current.hostClass
    val sizeChanged = asked.replicas != current.replicas ||
      asked.synchronous != current.synchronous || asked.retentionDays != current.retentionDays
    val managed = facts.projectManaged || asked.wantsOwnHost
    val shared  = facts.onShared(asked.host)
    if asksForOwn && !facts.cloud then
      CloudProviderNeeded.problem(OwnHostChoice, providers, None).map(CannotBe(_))
    else if asksForOwn && !facts.managed then Some(CannotBe(NeedsManaged))
    else if asksForOwn && !facts.ownHosts then Some(NotAllowed(OnlyShared))
    else if managed && !owner && (hostChanged || sizeChanged) then Some(NotAllowed(OwnersOnly))
    else if facts.backend.isDefined && hostChanged then Some(CannotBe(CannotMove))
    else if shared && (asked.replicas != 0 || asked.synchronous) then Some(CannotBe(SharedReplicas))
    else if shared && asked.retentionDays.isDefined then Some(CannotBe(SharedRetention))
    else if shared && asked.rehearse.isDefined then Some(CannotBe(BackupPhrases.SharedHostRestore))
    else None
