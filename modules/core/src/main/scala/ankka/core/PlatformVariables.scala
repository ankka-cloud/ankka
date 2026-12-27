package ankka.core

/**
 * Which variables are the platform's, said once.
 *
 * Two programs read this: the control plane refuses a descriptor that gives a variable only the
 * platform sets (`ServiceSpec.problems`), and the operator splits a process-hosted service's
 * environment between the platform's container and the developer's (`Rendering.containersFor`).
 * Before this object each kept a list of its own, and they had drifted.
 *
 * The operator depends on `crd` alone, so it cannot see `core`. It compiles **this same file**
 * instead (`operator`'s `unmanagedSources` in `build.sbt`). That is why the file imports nothing
 * outside the standard library: an import of anything else in `core` breaks the operator's build,
 * on purpose.
 */
private[ankka] object PlatformVariables:

  /** The service's secret key, which the platform's program alone holds. */
  val SecretKey: String = "ANKKA_SECRET_KEY"

  /**
   * How long a call to another service waits for its answer. The platform's program makes every
   * such call, for a process as for itself, so the setting is its.
   */
  val ServiceClientTimeout: String = "ANKKA_SERVICE_CLIENT_TIMEOUT"

  /** The port the service serves HTTP on. A descriptor declares the port instead. */
  val HttpPort: String = "ANKKA_HTTP_PORT"

  /** The port the service serves gRPC on. A descriptor declares `grpcPort` instead. */
  val GrpcPort: String = "ANKKA_GRPC_PORT"

  /** The collector an instance exports its telemetry to: the installation's to say, once. */
  val OtlpEndpoint: String = "ANKKA_OTLP_ENDPOINT"

  /** What is sent with the telemetry so the collector accepts it: a credential, from a Secret. */
  val OtlpHeaders: String = "ANKKA_OTLP_HEADERS"

  /**
   * Where the installation keeps service secrets and project secrets: `postgres` (each service's
   * database, the default) or `secret-manager`. The installation's to say, once.
   */
  val SecretBackend: String = "ANKKA_SECRET_BACKEND"

  /**
   * The phase of a move to Secret Manager each service performs when it starts: copy, check,
   * remove.
   */
  val SecretMove: String = "ANKKA_SECRET_MOVE"

  /**
   * Where a service writes the record of each read of a secret. A deployed service's runtime knows
   * the control plane's address already; this is for an installation that reaches it elsewhere.
   */
  val SecretRecordsUrl: String = "ANKKA_SECRET_RECORDS_URL"

  /** How many versions of a service secret Secret Manager keeps; the rest are destroyed. */
  val SecretVersionsKept: String = "ANKKA_SECRET_VERSIONS_KEPT"

  /**
   * Which object store the installation makes new buckets in, `garage` or `gcs` (feature 039). Read
   * by the operator, which renders a service's bucket in it, and the control plane, which refuses
   * what that store cannot give. Beside it the installation may still run Garage, where a bucket
   * made earlier stays until a member moves it.
   *
   * These three are the installation's settings, read from the operator's and the control plane's
   * own environment, and are never rendered on a service's pod, so they are in none of the lists
   * below: a descriptor that gives one gives its program a variable nothing reads.
   */
  val ObjectStoreBackend: String = "ANKKA_OBJECT_STORE_BACKEND"

  /** The installation's prefix for a bucket's name in Google Cloud Storage (feature 039). */
  val ObjectStorePrefix: String = "ANKKA_OBJECT_STORE_PREFIX"

  /** How many days a new bucket in Google Cloud Storage keeps a deleted object (feature 039). */
  val ObjectStoreSoftDeleteDays: String = "ANKKA_OBJECT_STORE_SOFT_DELETE_DAYS"

  /**
   * The installation's cloud provider (feature 044): `none`, or a name in `CloudProviders`. Read by
   * the operator, the control plane and the provider; never a descriptor's to give.
   */
  val CloudProvider: String = "ANKKA_CLOUD_PROVIDER"

  /** The one cloud account the installation's cloud resources are made in. */
  val CloudAccount: String = "ANKKA_CLOUD_ACCOUNT"

  /** The default location of anything made in the cloud account, in the installation's words. */
  val CloudLocation: String = "ANKKA_CLOUD_LOCATION"

  /** The one wrapping key the installation names, if any. */
  val CloudKmsKey: String = "ANKKA_CLOUD_KMS_KEY"

  /** How long the operator waits for a cloud request to be acknowledged before saying so. */
  val CloudAcknowledgementBound: String = "ANKKA_CLOUD_ACKNOWLEDGEMENT_BOUND"

  /** How long a replaced credential goes on working, which a provider honours. */
  val CloudRotationGrace: String = "ANKKA_CLOUD_ROTATION_GRACE"

  /**
   * The installation's database backend (feature 071): `cluster`, the Postgres the platform runs in
   * the cluster, or `managed`, one the cloud provider makes in the cloud account. The operator's
   * and the control plane's, as the four beside it are; never a descriptor's to give.
   */
  val DatabaseBackend: String = "ANKKA_DATABASE_BACKEND"

  /** The shared database host's class, in the installation's words; empty for the smallest. */
  val DatabaseClass: String = "ANKKA_DATABASE_CLASS"

  /** How many replicas the shared database host is asked for. */
  val DatabaseSharedReplicas: String = "ANKKA_DATABASE_SHARED_REPLICAS"

  /** Whether the shared database host's replicas are synchronous. */
  val DatabaseSharedSynchronous: String = "ANKKA_DATABASE_SHARED_SYNCHRONOUS"

  /** Whether a project may ask for a database host of its own: `allowed` or `refused`. */
  val DatabaseOwnHosts: String = "ANKKA_DATABASE_OWN_HOSTS"

  /** What `CloudProvider` says when the installation has no cloud provider. */
  val CloudProviderNone: String = "none"

  /**
   * The cloud providers the platform knows by name: the only cloud-specific thing in this
   * repository (FR-014). A provider for another cloud needs its name added here, and nothing else
   * on the platform's side.
   */
  val CloudProviders: Set[String] = Set("gcp")

  /** The installation's settings for its secret store, which reach the platform's program only. */
  val SecretStoreSettings: Set[String] =
    Set(
      SecretBackend,
      SecretMove,
      SecretRecordsUrl,
      SecretVersionsKept,
      CloudAccount,
      CloudLocation
    )

  /**
   * A service's name when it runs on a developer's machine, which names its topic sources' consumer
   * groups. A deployed service's name is its certificate's, so a descriptor that gives this is
   * refused, with a message of its own rather than as one of `PlatformOnly`: the platform does not
   * set it, it reads it nowhere.
   */
  val ServiceName: String = "ANKKA_SERVICE_NAME"

  /**
   * The project a service run on a developer's machine is of, which `ankka local up` gives beside
   * its name: together they are what a leave that allows changes names it by (feature 074). A
   * deployed service's project is its certificate's.
   */
  val ServiceProject: String = "ANKKA_SERVICE_PROJECT"

  /**
   * Where a service finds the grants that name it: a file in the project's ConfigMap, which every
   * platform container mounts. The platform's program reads it; a process never does.
   */
  val ProjectGrants: String = "ANKKA_PROJECT_GRANTS"

  /** The issuer a machine token names, which a service believes a machine token from. */
  val MachineIssuer: String = "ANKKA_MACHINE_ISSUER"

  /** Where a service fetches the keys a machine token is signed with. */
  val MachineJwksUrl: String = "ANKKA_MACHINE_JWKS_URL"

  /** The authority the keys' address is served under: the service authority's `ca.crt`. */
  val MachineJwksCa: String = "ANKKA_MACHINE_JWKS_CA"

  /**
   * The operator's settings for a registered machine's byte rates on the broker, and the control
   * plane's for its token route and the exposed broker's address. Read by those programs from their
   * own environment; never rendered onto a service.
   */
  val MachineProduceBytes: String      = "ANKKA_MACHINE_PRODUCE_BYTES"
  val MachineConsumeBytes: String      = "ANKKA_MACHINE_CONSUME_BYTES"
  val MachineRequestPercentage: String = "ANKKA_MACHINE_REQUEST_PERCENTAGE"
  val MachineByteRateCeiling: String   = "ANKKA_MACHINE_BYTE_RATE_CEILING"
  val MachineTokenRate: String         = "ANKKA_MACHINE_TOKEN_RATE"
  val BrokerExternalBootstrap: String  = "ANKKA_BROKER_EXTERNAL_BOOTSTRAP"

  /**
   * How many nodes the installation's broker has, as the control plane reports it on
   * `GET /installation`: set by the broker component that sizes the broker, beside the topic
   * defaults it sets. Unset, the control plane says the number is not stated. The control plane's
   * own setting, never a service's.
   */
  val BrokerNodes: String = "ANKKA_BROKER_NODES"

  /**
   * The installation's request limits at its gateway, as requests a minute for each client address:
   * what a service that states none is held to, and the most a descriptor may state. The control
   * plane's own settings, never a service's.
   */
  val RequestLimitDefault: String = "ANKKA_REQUEST_LIMIT_DEFAULT"
  val RequestLimitCeiling: String = "ANKKA_REQUEST_LIMIT_CEILING"

  /**
   * The address ranges the installation's closed paths answer, comma-separated. The operator writes
   * them into the gateway's policies.
   */
  val TrustedRanges: String = "ANKKA_TRUSTED_RANGES"

  /** The addresses the installation's own clusters reach its hostnames from, comma-separated. */
  val OwnAddresses: String = "ANKKA_OWN_ADDRESSES"

  /** The address ranges refused at every hostname of the installation, comma-separated. */
  val DeniedRanges: String = "ANKKA_DENIED_RANGES"

  /** Which installation this service runs at, for a replicated entity's home (feature 051). */
  val Installation: String = "ANKKA_INSTALLATION"

  /**
   * The other installations this one replicates with, by name alone, comma-separated (spec 057):
   * for an installation reached through a transport beside the runtime's own, which needs no
   * database settings. A name that also has `ANKKA_INSTALLATION_<NAME>_DB_*` is one installation
   * with a database.
   */
  val Installations: String = "ANKKA_INSTALLATIONS"

  /**
   * Another installation's journal, for the runtime's own replication transport:
   * `ANKKA_INSTALLATION_<NAME>_DB_HOST` and the rest of a database's settings.
   */
  val InstallationPrefix: String = "ANKKA_INSTALLATION_"

  /**
   * Where the installation's model server is (feature 053): its door's address, which the
   * platform's program calls with the service's own certificate. The operator renders it on every
   * platform container when the installation has a model server; a descriptor never gives it.
   *
   * Deliberately outside `ANKKA_MODEL_`: that family is `ANKKA_MODEL_<NAME>_<FIELD>`, a model
   * provider's settings, and any name under it would be read as a provider's.
   */
  val ModelsAddress: String = "ANKKA_MODELS_ADDRESS"

  /**
   * Whether the installation erases personal data (feature 042): `on` when it runs the keyring,
   * `off` (the default) otherwise. Read by the control plane, which reports it on
   * `GET /installation` and refuses a service that declares personal fields while it is off, and by
   * the operator. Set by the keyring's component, never by a service.
   */
  val Erasure: String = "ANKKA_ERASURE"

  /**
   * How many instances of the keyring run (feature 042): 2 by default. Reported beside `Erasure`.
   */
  val KeyringInstances: String = "ANKKA_KEYRING_INSTANCES"

  /**
   * How long after an erasure is applied the control plane keeps asking each service to run its
   * erasure handler again (feature 042), as a duration such as `30d`: 30 days by default.
   */
  val ErasureRerunWindow: String = "ANKKA_ERASURE_RERUN_WINDOW"

  /**
   * Where the installation's keyring is (feature 042): rendered by the operator for a service that
   * declares personal fields, which the platform's program reaches with the service's own
   * certificate. A descriptor never gives it.
   */
  val KeyringAddress: String = "ANKKA_KEYRING_ADDRESS"

  /**
   * Where a locally run service's console endpoint listens, as `host:port` (feature 042): loopback
   * on an ephemeral port when unset. Set only by a test kit that runs the sidecar in a container
   * and reaches the endpoint from the host (`0.0.0.0:9012`, which Docker publishes), as it sets
   * `ANKKA_SIDECAR_BIND`. The endpoint is never started on the platform, and a descriptor that
   * gives the variable is refused.
   */
  val LocalEndpointAddress: String = "ANKKA_OBSERVABILITY_ADDRESS"

  /**
   * Whether a service may act for a person at this installation (feature 073), `admitted` or
   * `refused`; the longest a leave lasts; and the installation's own services, which any person may
   * give leave to. The control plane's own settings, never a service's.
   */
  val ActingForPeople: String   = "ANKKA_ACTING_FOR_PEOPLE"
  val LeaveBound: String        = "ANKKA_LEAVE_BOUND"
  val ActingOwnServices: String = "ANKKA_ACTING_OWN_SERVICES"

  /**
   * Whether a leave may allow changes at this installation (feature 074), `admitted` or `refused`,
   * and the longest such a leave lasts. The control plane's own settings, never a service's.
   */
  val ChangingForPeople: String = "ANKKA_CHANGING_FOR_PEOPLE"
  val ChangeLeaveBound: String  = "ANKKA_CHANGE_LEAVE_BOUND"

  /** Where the installation's console is, when it runs one: the control plane's own setting. */
  val ConsoleUrl: String = "ANKKA_CONSOLE_URL"

  /**
   * Set by the platform alone, by exact name. A descriptor that gives one is refused: the operator
   * sets each of them, and two values for one would leave the pod with whichever came last.
   */
  val PlatformOnly: Set[String] = Set(
    HttpPort,
    GrpcPort,
    // How a node finds its peers in a cluster.
    "ANKKA_CLUSTER_MODE",
    "POD_IP",
    "ANKKA_CLUSTER_SERVICE",
    "ANKKA_CLUSTER_POD_SELECTOR",
    "ANKKA_CLUSTER_CONTACT_POINTS",
    "ANKKA_NAMESPACE_PREFIX",
    // How the sidecar and a process find each other.
    "ANKKA_PROCESS_PORT",
    "ANKKA_PROCESS_ADDRESS",
    "ANKKA_SIDECAR_PORT",
    "ANKKA_SIDECAR_ADDRESS",
    "ANKKA_SIDECAR_BIND",
    // Where a local service's console endpoint listens, for a test kit's container.
    LocalEndpointAddress,
    // Where telemetry goes: the installation's, given only to the platform's program.
    OtlpEndpoint,
    OtlpHeaders,
    // The installation's cloud (feature 044): named once, for the platform's processes only.
    CloudProvider,
    CloudAccount,
    CloudLocation,
    CloudKmsKey,
    CloudAcknowledgementBound,
    CloudRotationGrace,
    // Where the installation's project databases are made (feature 071).
    DatabaseBackend,
    DatabaseClass,
    DatabaseSharedReplicas,
    DatabaseSharedSynchronous,
    DatabaseOwnHosts,
    // Which grants name the service, and how it believes a machine's token.
    ProjectGrants,
    MachineIssuer,
    MachineJwksUrl,
    MachineJwksCa,
    // Which installation this is, and which others it replicates with: the platform names them, so
    // two services cannot both claim one.
    Installation,
    Installations,
    // Where the installation's model server is (feature 053).
    ModelsAddress,
    // Where the installation's keyring is (feature 042).
    KeyringAddress,
    // Whom the installation's gateway admits and refuses: the operator's to read, on no pod.
    TrustedRanges,
    OwnAddresses,
    DeniedRanges,
    // Whether, for how long and for whom a service acts for a person, and where the console is
    // (feature 073): the control plane's to read, on no pod.
    ActingForPeople,
    LeaveBound,
    ActingOwnServices,
    ChangingForPeople,
    ChangeLeaveBound,
    ConsoleUrl,
    // Which project a local service is of: `ankka local up`'s to say.
    ServiceProject
  ) ++ SecretStoreSettings

  /**
   * For the platform's program and never the developer's. A descriptor may give them — a model's
   * key, a database it supplies, a secret key of its own, the issuers it accepts tokens from, how
   * long a call to another service waits, a socket's limits, an MCP server's address and credential
   * — and they go to the platform's container only: the sidecar runs the agent loop, connects to
   * the database and to MCP servers, holds the secret store, verifies tokens, calls other services
   * and holds sockets, handing the process only the principal, the answers and the frames.
   */
  val RuntimeOnlyPrefixes: Vector[String] =
    Vector(
      "ANTHROPIC_",
      // OpenAI's key and the SDK's own settings (feature 052): the sidecar talks to the model.
      "OPENAI_",
      "ANKKA_MODEL_",
      "ANKKA_DB_",
      "ANKKA_AUTH_",
      "ANKKA_SOCKET_",
      "ANKKA_MCP_",
      // A declared broker's address and credential (feature 037): the platform's program connects;
      // the process never sees them.
      "ANKKA_TOPIC_BROKER_",
      // A view's watch and stream limits, and the SSE heartbeat: the platform's program holds the
      // watches and serves the streams.
      "ANKKA_VIEW_",
      "ANKKA_SSE_",
      // Another installation's journal (feature 051): the platform's program replicates; the
      // process never sees a sibling's database credential.
      InstallationPrefix
    )
  val RuntimeOnlyNames: Set[String] = Set(SecretKey, ServiceClientTimeout) ++ SecretStoreSettings

  /** Where a web-hosted service's program listens. */
  val WebPort: String = "PORT"

  /** Where a web-hosted service's program calls the project's services, through its proxy. */
  val ServicesUrl: String = "ANKKA_SERVICES_URL"

  /**
   * What the platform tells a web-hosted service's program, by exact name. A web-hosted descriptor
   * may not give them; to a service of any other hosting they are ordinary names.
   */
  val WebOnly: Set[String] = Set(WebPort, ServicesUrl)

  /** Given to both programs of a process-hosted service: the broker's. */
  val SharedPrefixes: Vector[String] = Vector("ANKKA_KAFKA_")

  /** Read by the platform's program from its own environment, whoever set them. */
  val RuntimeReadPrefixes: Vector[String] =
    Vector("ANKKA_CLUSTER_", "ANKKA_SIDECAR_", "ANKKA_PROCESS_")
  val RuntimeReadNames: Set[String] = Set("ANKKA_BASE_DOMAIN", "ANKKA_HTTPS_PORT")

  def platformOnly(name: String): Boolean = PlatformOnly.contains(name)

  def runtimeOnly(name: String): Boolean =
    RuntimeOnlyNames.contains(name) || RuntimeOnlyPrefixes.exists(name.startsWith)

  def shared(name: String): Boolean = SharedPrefixes.exists(name.startsWith)

  /**
   * The developer's program's own, never the platform's: where its bucket is and how to reach it
   * (feature 034). In none of the lists above, so they reach a process unwithheld. A descriptor
   * that gives one has an object store of its own, and cannot also ask the platform for a bucket.
   */
  val ObjectStoragePrefix: String = "ANKKA_S3_"

  def objectStorage(name: String): Boolean = name.startsWith(ObjectStoragePrefix)

  /**
   * Which store the storage client stands on (feature 055): `s3`, `directory` or `memory`. The
   * developer's program's own, like `ANKKA_S3_`, and in no list above: a laptop or a test sets it,
   * the platform never does.
   */
  val StorageBackend: String = "ANKKA_STORAGE_BACKEND"

  /** Where the directory store keeps a laptop's objects. The developer's program's own. */
  val StorageDir: String = "ANKKA_STORAGE_DIR"

  /**
   * The `<NAME>` in a named bucket's variables (`ANKKA_S3_BUCKET_<NAME>` and the rest): the
   * bucket's name upper-cased, with `-` as `_`. A bucket's name is lower-case letters, digits and
   * `-`, so the derivation is total and `bucketNameOf` undoes it. The operator writes the variables
   * and the runtime reads them through these two functions, so the two cannot spell a name apart.
   */
  def bucketVariableSuffix(bucket: String): String =
    bucket.toUpperCase(java.util.Locale.ROOT).replace('-', '_')

  /** The bucket a variable's `<NAME>` names: the inverse of `bucketVariableSuffix`. */
  def bucketNameOf(suffix: String): String =
    suffix.toLowerCase(java.util.Locale.ROOT).replace('_', '-')
