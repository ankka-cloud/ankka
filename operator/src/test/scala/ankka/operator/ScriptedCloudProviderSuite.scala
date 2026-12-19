package ankka.operator

import ankka.crd.{CloudKinds, CloudResourceSpec, CloudResourceStatus, CloudSubject}
import ankka.operator.cloud.{
  Ended,
  Issued,
  ScriptedDatabaseAccount,
  ScriptedDatabases,
  ScriptedFulfilment,
  ScriptedMemory,
  ScriptedServers,
  ScriptedStore,
  SecretWrites
}

import java.time.Instant
import scala.collection.mutable
import scala.concurrent.duration.DurationInt

/**
 * The scripted cloud provider's answers (feature 044), held to the rules a real provider must keep
 * (`docs/platform/cloud-provider.md`): every kind answered with made-up outputs, recovery, refusal,
 * and a credential offered once, replaced by a raised generation and ended after the grace.
 */
class ScriptedCloudProviderSuite extends munit.FunSuite:

  private val start = Instant.parse("2026-10-09T12:00:00Z")

  /** A Secret store that remembers only what was offered, and answers a create as the API would. */
  private final class Secrets extends SecretWrites:
    val held    = mutable.Map.empty[(String, String), Map[String, String]]
    val patches = mutable.ArrayBuffer.empty[String]
    def create(ns: String, name: String, e: Map[String, String]) =
      if held.contains(ns -> name) then SecretWrites.Outcome.Exists
      else
        held(ns -> name) = e
        SecretWrites.Outcome.Created
    def patch(ns: String, name: String, e: Map[String, String]): Unit =
      patches += name
      held(ns -> name) = held.getOrElse(ns -> name, Map.empty) ++ e

  private final class Fixture(memory: ScriptedMemory = new ScriptedMemory, acct: String = "acct"):
    var now     = start
    val secrets = new Secrets
    val f       = ScriptedFulfilment("gcp", acct, "europe-west2", 20.seconds, () => now, memory)
    def fulfil(
        name: String,
        spec: CloudResourceSpec,
        generation: Long = 1L,
        previous: Option[CloudResourceStatus] = None
    ) = f.fulfil("ankka-shop", name, spec, generation, previous, secrets)

  private val reports = CloudSubject("shop", "reports")

  private def spec(kind: String, parameters: (String, String)*): CloudResourceSpec =
    CloudResourceSpec("gcp", kind, reports, parameters = parameters.toMap)

  private val bucket = spec(
    CloudKinds.Bucket,
    "purpose"        -> "service",
    "location"       -> "europe-west2",
    "versioning"     -> "false",
    "softDeleteDays" -> "0",
    "corsOrigins"    -> "",
    "kmsKey"         -> ""
  )

  private def credential(generation: Long, bucketName: String = "acct-shop-reports") =
    spec(
      CloudKinds.BucketCredential,
      "bucket"     -> bucketName,
      "identity"   -> "reports@acct.scripted",
      "secretName" -> "reports-storage"
    ).copy(credentialGeneration = generation)

  private val everyKind = Vector(
    spec(CloudKinds.Identity, "serviceAccount" -> "reports"),
    spec(CloudKinds.SecretAccess, "identity"   -> "i", "own" -> "a", "read" -> ""),
    spec(
      CloudKinds.SecretSync,
      "secretName"      -> "checkout",
      "entries"         -> "A=a",
      "entryGeneration" -> "4"
    ),
    bucket,
    credential(1),
    // To the identity the first request made, as Cloud KMS grants a key to an identity it holds.
    spec(CloudKinds.WrappingKey, "identity" -> "reports@acct.scripted", "key" -> "keys/ankka")
  )

  /** The three database kinds (feature 071), each on what the one before it answered. */
  private val everyDatabaseKind = Vector(
    "platform.database-host" -> spec(
      CloudKinds.DatabaseHost,
      "purpose"       -> "shared",
      "location"      -> "europe-west2",
      "class"         -> "large",
      "replicas"      -> "0",
      "synchronous"   -> "false",
      "retentionDays" -> "30",
      "kmsKey"        -> "keys/ankka"
    ),
    "reports-database" -> spec(
      CloudKinds.Database,
      "host" -> "platform-database-host",
      "name" -> "shop_reports"
    ),
    "reports-database-credential" -> spec(
      CloudKinds.DatabaseCredential,
      "host"       -> "platform-database-host",
      "database"   -> "shop_reports",
      "access"     -> "own",
      "secretName" -> "reports-db-login"
    ).copy(credentialGeneration = 1L)
  )

  test("a wrapping key is refused to an identity the provider never made for the subject") {
    val fx      = Fixture()
    val refused = fx.fulfil("reports-wrapping-key", everyKind(5))
    assertEquals(refused.phase, "Failed")
    assert(refused.detail.exists(_.contains("reports@acct.scripted")), refused.toString)
    fx.fulfil("reports-identity", everyKind(0)): Unit
    assertEquals(fx.fulfil("reports-wrapping-key", everyKind(5)).phase, "Ready")
    // Another subject's identity is not this one's.
    val other = everyKind(5).copy(subject = CloudSubject("shop", "other"))
    assertEquals(fx.fulfil("other-wrapping-key", other).phase, "Failed")
  }

  test("every kind is fulfilled, acknowledged at its generation, in the account, by the script") {
    val fx  = Fixture()
    val all = everyKind.zipWithIndex.map((s, i) => s"request-$i" -> s) ++ everyDatabaseKind
    assertEquals(all.map(_._2.kind), CloudKinds.all)
    all.foreach { (name, s) =>
      val status = fx.fulfil(name, s, generation = 3L)
      assertEquals(status.observedGeneration, Some(3L), s.kind)
      assertEquals(status.phase, "Ready", s.kind)
      assertEquals(status.account, "acct", s.kind)
      assertEquals(status.location, "europe-west2", s.kind)
      assert(status.providerVersion.startsWith("scripted"), status.providerVersion)
      assertEquals(
        status.outputs.keySet,
        CloudRequests.Keys.outputs(s.kind) --
          CloudRequests.Keys.optionalOutputs.getOrElse(s.kind, Set.empty),
        s.kind
      )
    }
    assertEquals(fx.f.reached.get, 0)
  }

  test("the outputs are made up, and say so") {
    val fx = Fixture()
    assertEquals(
      fx.fulfil("reports-identity", everyKind(0)).outputs,
      Map(
        "identity"                  -> "reports@acct.scripted",
        "serviceAccountAnnotations" -> "scripted.example/identity=reports"
      )
    )
    assertEquals(
      fx.fulfil("reports-bucket", bucket).outputs,
      Map(
        "bucket"   -> BucketNames.name("acct", "shop", "reports"),
        "endpoint" -> "https://storage.scripted.invalid",
        "region"   -> "europe-west2"
      )
    )
    assertEquals(fx.fulfil("k", everyKind(5)).outputs, Map("key" -> "keys/ankka"))
  }

  test("a secret sync creates the named Secret and says which entries it kept in step") {
    val fx     = Fixture()
    val status = fx.fulfil("shop.secret-sync", everyKind(2))
    assertEquals(status.outputs, Map("entryGeneration" -> "4"))
    assertEquals(fx.secrets.held("ankka-shop" -> "checkout"), Map("A" -> "scripted-value-of-a"))
    assertEquals(fx.secrets.patches.toVector, Vector.empty)
  }

  test("a secret sync of a Secret that is already there patches it") {
    // On Secret Manager nothing but the provider writes the project's Secret, so the first sync
    // finds none and must create it; every later one finds it and patches.
    val fx = Fixture()
    fx.fulfil("shop.secret-sync", everyKind(2)): Unit
    fx.fulfil("shop.secret-sync", everyKind(2)): Unit
    assertEquals(fx.secrets.patches.toVector, Vector("checkout"))
  }

  test("a second request for what it made before is recovered") {
    val memory = new ScriptedMemory
    val first  = Fixture(memory).fulfil("reports-bucket", bucket)
    val again  = Fixture(memory).fulfil("reports-bucket", bucket)
    assertEquals(first.phase, "Ready")
    assertEquals(again.phase, "Recovered")
    assert(again.recovered)
    assertEquals(again.outputs("bucket"), first.outputs("bucket"))
  }

  test("a kind it does not implement is refused, naming the kind and its version") {
    val status = Fixture().fulfil("x", spec("managed-database"))
    assertEquals(status.phase, "Failed")
    assertEquals(status.detail, Some("kind managed-database is not implemented by scripted 0.1.0"))
  }

  test("a request now in another account or location is refused, never moved") {
    val memory = new ScriptedMemory
    Fixture(memory).fulfil("reports-bucket", bucket)
    val moved = Fixture(memory, acct = "other").fulfil("reports-bucket", bucket)
    assertEquals(moved.phase, "Failed")
    assertEquals(moved.detail, Some("made in another account or location"))
    val elsewhere = Fixture(memory).fulfil(
      "reports-bucket",
      bucket.copy(parameters = bucket.parameters + ("location" -> "us-east1"))
    )
    assertEquals(elsewhere.detail, Some("made in another account or location"))
  }

  test("a request the script names fails with the script's reason") {
    val fx = Fixture()
    fx.f.failing("reports-bucket", "the location is refused")
    val status = fx.fulfil("reports-bucket", bucket)
    assertEquals(status.phase, "Failed")
    assertEquals(status.detail, Some("the location is refused"))
  }

  test("a backup bucket's credential is refused to anyone but the project's database") {
    val fx     = Fixture()
    val backup = CloudSubject("shop")
    fx.fulfil(
      "shop.identity",
      CloudResourceSpec(
        "gcp",
        CloudKinds.Identity,
        backup,
        parameters = Map("serviceAccount" -> "shop-db")
      )
    )
    val wrong = fx.fulfil(
      "shop.backup-credential",
      credential(1, bucketName = "acct-shop--backup").copy(subject = backup)
    )
    assertEquals(wrong.detail, Some("a backup bucket is granted only to its project's database"))
    val right = fx.fulfil(
      "shop.backup-credential",
      credential(1, bucketName = "acct-shop--backup").copy(
        subject = backup,
        parameters = credential(1).parameters ++ Map(
          "bucket"   -> "acct-shop--backup",
          "identity" -> "shop-db@acct.scripted"
        )
      )
    )
    assertEquals(right.phase, "Ready")
  }

  // The credential, written once (credential.feature).

  test("a bucket credential request is fulfilled by offering the secret once") {
    val fx     = Fixture()
    val status = fx.fulfil("reports-storage-credential", credential(1))
    assertEquals(status.phase, "Ready")
    assertEquals(status.outputs, Map("secretName" -> "reports-storage"))
    assertEquals(status.credentialGeneration, Some(1L))
    assertEquals(fx.f.issued, Vector(Issued("reports-storage", 1, start)))
    assertEquals(fx.f.ended, Vector.empty)
    assert(fx.secrets.held.contains("ankka-shop" -> "reports-storage"))
    assertEquals(fx.secrets.patches.toVector, Vector.empty, "a first credential is a create")
  }

  test("a bucket credential request whose secret is already there ends the credential just made") {
    val fx = Fixture()
    fx.secrets.held("ankka-shop" -> "reports-storage") = Map("ANKKA_S3_ACCESS_KEY" -> "before")
    val status = fx.fulfil("reports-storage-credential", credential(1))
    assertEquals(status.phase, "Ready")
    assertEquals(status.outputs, Map("secretName" -> "reports-storage"))
    assertEquals(fx.f.issued.size, 1)
    assertEquals(fx.f.ended, Vector(Ended("reports-storage", 1, start, "conflict")))
    assertEquals(
      fx.secrets.held("ankka-shop" -> "reports-storage")("ANKKA_S3_ACCESS_KEY"),
      "before"
    )
  }

  test("a request answered at its generation issues nothing more") {
    val fx    = Fixture()
    val first = fx.fulfil("reports-storage-credential", credential(1))
    val again = fx.fulfil("reports-storage-credential", credential(1), previous = Some(first))
    assertEquals(fx.f.issued.size, 1)
    assertEquals(again.credentialGeneration, Some(1L))
  }

  test(
    "raising the credential generation replaces the credential and ends the old one after the grace"
  ) {
    val fx    = Fixture()
    val first = fx.fulfil("reports-storage-credential", credential(1))
    val keyOf = () => fx.secrets.held("ankka-shop" -> "reports-storage")("ANKKA_S3_ACCESS_KEY")
    val old   = keyOf()
    fx.now = start.plusSeconds(60)
    val second =
      fx.fulfil(
        "reports-storage-credential",
        credential(2),
        generation = 2L,
        previous = Some(first)
      )
    assertEquals(second.credentialGeneration, Some(2L))
    assertEquals(second.credentialReportedAt, Some(fx.now.toString))
    assertNotEquals(keyOf(), old, "the same Secret, patched with the new credential")
    assertEquals(fx.secrets.patches.toVector, Vector("reports-storage"))
    assertEquals(fx.f.issued.map(_.generation), Vector(1L, 2L))
    fx.now = start.plusSeconds(79)
    assertEquals(fx.f.endDue(), Vector.empty, "the old credential works until the grace has passed")
    fx.now = start.plusSeconds(80)
    assertEquals(fx.f.endDue().map(e => e.generation -> e.why), Vector(1L -> "rotated"))
    assertEquals(fx.f.ended.map(_.generation), Vector(1L))
    assertEquals(fx.f.endDue(), Vector.empty, "ended once")
  }

  test("a later generation of a recovered request stays recovered") {
    val memory = new ScriptedMemory
    Fixture(memory).fulfil("reports-storage-credential", credential(1))
    val fx    = Fixture(memory)
    val first = fx.fulfil("reports-storage-credential", credential(1))
    val bump  = fx.fulfil("reports-storage-credential", credential(2), 2L, Some(first))
    assert(first.recovered && bump.recovered)
  }

  // Feature 039 (research R1a D7): a Garage standing in for the cloud.

  /**
   * Garage as far as the scripted provider uses it: buckets by name, keys, grants, CORS, expiry.
   */
  private final class Garage extends ObjectStore:
    val buckets                                  = mutable.Map.empty[String, BucketInfo]
    val keys                                     = mutable.Map.empty[String, String] // id -> name
    val expiries                                 = mutable.Map.empty[String, Instant]
    private var n                                = 0
    def bucket(name: String): Option[BucketInfo] = buckets.get(name)
    def createBucket(name: String): BucketInfo   =
      val made = BucketInfo(s"id-$name", start, Set.empty)
      buckets(name) = made
      made
    def keysNamed(name: String): Vector[String] = keys.collect { case (id, `name`) => id }.toVector
    def createKey(name: String): IssuedKey      =
      n += 1
      keys(s"GK$n") = name
      IssuedKey(s"GK$n", s"secret-$n")
    def deleteKey(accessKeyId: String): Unit                               = keys -= accessKeyId
    def allow(bucketId: String, accessKeyId: String, write: Boolean): Unit =
      update(bucketId)(b => b.copy(allowedKeys = b.allowedKeys + accessKeyId))
    def setCors(bucketId: String, origins: Seq[String]): Unit =
      update(bucketId)(_.copy(corsOrigins = origins))
    def setWebsite(bucketId: String, enabled: Boolean): Unit =
      update(bucketId)(_.copy(website = enabled))
    def expire(accessKeyId: String, at: Instant): Unit = expiries(accessKeyId) = at
    def keyInfo(accessKeyId: String): Option[KeyInfo]  =
      keys.get(accessKeyId).map(KeyInfo(accessKeyId, _, false, expiries.get(accessKeyId)))
    def keysOf(bucket: String): Vector[KeyInfo]                       = Vector.empty
    def deny(bucketId: String, accessKeyId: String): Unit             = ()
    private def update(id: String)(f: BucketInfo => BucketInfo): Unit =
      buckets.find(_._2.id == id).foreach((name, b) => buckets(name) = f(b))

  private final class InGarage:
    var now     = start
    val garage  = new Garage
    val secrets = new Secrets
    val f       = ScriptedFulfilment(
      "gcp",
      "acct",
      "europe-west2",
      20.seconds,
      () => now,
      store = ScriptedStore.InGarage(
        garage,
        "http://garage.garage-system.svc:3900",
        "garage",
        publicBase = "https://storage.store.example.test"
      )
    )
    def fulfil(
        name: String,
        spec: CloudResourceSpec,
        generation: Long = 1L,
        previous: Option[CloudResourceStatus] = None
    ) = f.fulfil("ankka-shop", name, spec, generation, previous, secrets)

  private val named = BucketNames.name("t", "shop", "reports")

  private def garageBucket(origins: String = "") =
    spec(
      CloudKinds.Bucket,
      "purpose"     -> "service",
      "location"    -> "europe-west2",
      "corsOrigins" -> origins,
      "namePrefix"  -> "t"
    )

  test(
    "in Garage: a bucket is made under the contract's name with its origins, at the store's port"
  ) {
    val fx     = InGarage()
    val status =
      fx.fulfil("reports-bucket", garageBucket("https://play.example,https://shop.example"))
    assertEquals(
      status.outputs,
      Map(
        "bucket"   -> named,
        "endpoint" -> "http://garage.garage-system.svc:3900",
        "region"   -> "garage"
      )
    )
    assertEquals(
      fx.garage.buckets(named).corsOrigins,
      Seq("https://play.example", "https://shop.example")
    )
  }

  test("in Garage: a credential is a key allowed on its bucket, written once into its Secret") {
    val fx = InGarage()
    fx.fulfil("reports-bucket", garageBucket())
    fx.fulfil("reports-storage-credential", credential(1, bucketName = named))
    val held = fx.secrets.held("ankka-shop" -> "reports-storage")
    assertEquals(held("ANKKA_S3_ACCESS_KEY"), "GK1")
    assertEquals(held("ANKKA_S3_SECRET_KEY"), "secret-1")
    assertEquals(fx.garage.buckets(named).allowedKeys, Set("GK1"))
  }

  test(
    "in Garage: a raised generation is a new key, and the old one ends by the store's clock after the grace"
  ) {
    val fx = InGarage()
    fx.fulfil("reports-bucket", garageBucket())
    val first = fx.fulfil("reports-storage-credential", credential(1, bucketName = named))
    fx.now = start.plusSeconds(60)
    fx.fulfil(
      "reports-storage-credential",
      credential(2, bucketName = named),
      2L,
      Some(first)
    )
    assertEquals(fx.secrets.held("ankka-shop" -> "reports-storage")("ANKKA_S3_ACCESS_KEY"), "GK2")
    assertEquals(fx.garage.buckets(named).allowedKeys, Set("GK1", "GK2"))
    assertEquals(fx.garage.expiries.toMap, Map("GK1" -> start.plusSeconds(80)))
  }

  test("in Garage: a credential whose Secret is already there is ended at once") {
    val fx = InGarage()
    fx.fulfil("reports-bucket", garageBucket())
    fx.secrets.held("ankka-shop" -> "reports-storage") = Map("ANKKA_S3_ACCESS_KEY" -> "before")
    fx.fulfil("reports-storage-credential", credential(1, bucketName = named))
    assertEquals(fx.garage.expiries.toMap, Map("GK1" -> start))
    assertEquals(
      fx.secrets.held("ankka-shop" -> "reports-storage")("ANKKA_S3_ACCESS_KEY"),
      "before"
    )
  }

  // Feature 055: a bucket per name, a public one, one credential over several.

  private def namedBucket(name: String, public: Boolean) =
    garageBucket().copy(parameters =
      garageBucket().parameters ++ Map("name" -> name, "public" -> public.toString)
    )

  test("055: a named bucket is made under its own name, beside the unnamed one, not over it") {
    val fx      = InGarage()
    val unnamed = fx.fulfil("reports-bucket", garageBucket())
    val photos  = fx.fulfil("reports-bucket-photos", namedBucket("photos", public = true))
    val uploads = fx.fulfil("reports-bucket-uploads", namedBucket("uploads", public = false))
    val names   = Vector(unnamed, photos, uploads).map(_.outputs("bucket"))
    assertEquals(names.distinct.size, 3, names.toString)
    assertEquals(photos.outputs("bucket"), BucketNames.named("t", "shop", "reports", "photos"))
    assertEquals(unnamed.outputs("bucket"), named)
    assertEquals(photos.phase, "Ready")
    assert(fx.f.holds(CloudKinds.Bucket, reports))
    assertEquals(fx.garage.buckets.keySet, names.toSet)
  }

  test(
    "055: a public bucket is open to anyone and answers its public address; a signed one is not"
  ) {
    val fx      = InGarage()
    val photos  = fx.fulfil("reports-bucket-photos", namedBucket("photos", public = true))
    val uploads = fx.fulfil("reports-bucket-uploads", namedBucket("uploads", public = false))
    val made    = photos.outputs("bucket")
    assertEquals(
      photos.outputs.get("publicUrl"),
      Some(s"https://storage.store.example.test/$made")
    )
    assert(fx.garage.buckets(made).website)
    assertEquals(uploads.outputs.get("publicUrl"), None)
    assert(!fx.garage.buckets(uploads.outputs("bucket")).website)
  }

  test("055: with no content delivery network, a public bucket's address is Google's own") {
    val fx     = Fixture()
    val photos = fx.fulfil("reports-bucket-photos", namedBucket("photos", public = true))
    assertEquals(
      photos.outputs.get("publicUrl"),
      Some(s"https://storage.googleapis.com/${photos.outputs("bucket")}")
    )
  }

  test("055: one credential over three buckets is one key, granted on each") {
    val fx      = InGarage()
    val buckets = Vector(
      fx.fulfil("reports-bucket", garageBucket()),
      fx.fulfil("reports-bucket-photos", namedBucket("photos", public = true)),
      fx.fulfil("reports-bucket-uploads", namedBucket("uploads", public = false))
    ).map(_.outputs("bucket"))
    val over = spec(
      CloudKinds.BucketCredential,
      "buckets"    -> buckets.mkString(","),
      "identity"   -> "reports@acct.scripted",
      "secretName" -> "reports-storage"
    ).copy(credentialGeneration = 1L)
    val status = fx.fulfil("reports-storage-credential", over)
    assertEquals(status.phase, "Ready")
    assertEquals(fx.f.issued.size, 1)
    buckets.foreach(b => assertEquals(fx.garage.buckets(b).allowedKeys, Set("GK1"), b))
    assertEquals(fx.secrets.held("ankka-shop" -> "reports-storage")("ANKKA_S3_ACCESS_KEY"), "GK1")
  }

  test(
    "055: a bucket named after the credential is granted to the same key, with nothing reissued"
  ) {
    val fx    = InGarage()
    val first = fx.fulfil("reports-bucket", garageBucket()).outputs("bucket")
    def over(buckets: Vector[String]) = spec(
      CloudKinds.BucketCredential,
      "buckets"    -> buckets.mkString(","),
      "identity"   -> "reports@acct.scripted",
      "secretName" -> "reports-storage"
    ).copy(credentialGeneration = 1L)
    val issued = fx.fulfil(
      "reports-storage-credential",
      over(Vector(first)).copy(parameters =
        Map(
          "bucket"     -> first,
          "identity"   -> "reports@acct.scripted",
          "secretName" -> "reports-storage"
        )
      )
    )
    val photos =
      fx.fulfil("reports-bucket-photos", namedBucket("photos", public = true)).outputs("bucket")
    fx.fulfil("reports-storage-credential", over(Vector(first, photos)), 2L, Some(issued))
    assertEquals(fx.f.issued.size, 1)
    assertEquals(fx.garage.buckets(photos).allowedKeys, Set("GK1"))
    assertEquals(fx.garage.buckets(first).allowedKeys, Set("GK1"))
  }

  // ── Managed databases (feature 071) ───────────────────────────────────────

  /** A provider over an account and a Secret store that outlive it, as the cloud and cluster do. */
  private final class Databases(
      val account: ScriptedDatabaseAccount = ScriptedDatabaseAccount(),
      val secrets: Secrets = new Secrets,
      var now: Instant = start,
      without: Set[String] = Set.empty,
      mostReplicas: Int = 1
  ):
    def provider() = ScriptedFulfilment(
      "gcp",
      "acct",
      "europe-west2",
      20.seconds,
      () => now,
      databaseAccount = account,
      without = without,
      mostReplicas = mostReplicas
    )
    var f       = provider()
    val servers = account.servers.asInstanceOf[ScriptedServers.MadeUp]

    /** The provider's process ends and another starts: what it had in memory is gone. */
    def restart(): Unit = f = provider()

    def fulfil(
        name: String,
        spec: CloudResourceSpec,
        generation: Long = 1L,
        previous: Option[CloudResourceStatus] = None
    ) = f.fulfil("ankka-shop", name, spec, generation, previous, secrets)

    def hostRequest(purpose: String, more: (String, String)*): CloudResourceSpec = spec(
      CloudKinds.DatabaseHost,
      (Vector(
        "purpose"       -> purpose,
        "location"      -> "europe-west2",
        "class"         -> "",
        "replicas"      -> "0",
        "synchronous"   -> "false",
        "retentionDays" -> "30",
        "kmsKey"        -> ""
      ) ++ more)*
    )

    def loginRequest(generation: Long, host: String = "shop-database-host") = spec(
      CloudKinds.DatabaseCredential,
      "host"       -> host,
      "database"   -> "shop_reports",
      "access"     -> "own",
      "secretName" -> "reports-db-login"
    ).copy(credentialGeneration = generation)

    def databaseRequest(host: String = "shop-database-host") =
      spec(CloudKinds.Database, "host" -> host, "name" -> "shop_reports")

    /** A host of the project's own, with the service's database on it. */
    def made(): Unit =
      fulfil("shop.database-host", hostRequest("project")): Unit
      fulfil("reports-database", databaseRequest()): Unit

    def held: String = secrets.held("ankka-shop" -> "reports-db-login")("ANKKA_DB_USER")
    def admits(login: String, host: String = "shop-database-host"): Boolean =
      servers.admits(host, login)

  test("a database host is made once, and found again by a provider that starts afterwards") {
    val fx    = Databases()
    val first = fx.fulfil("shop.database-host", fx.hostRequest("project"))
    assertEquals(first.phase, "Ready")
    assertEquals(first.outputs("hostId"), "shop-database-host")
    assertEquals(first.outputs("backups"), "on")
    assertEquals(first.outputs("instances"), "1")
    fx.now = start.plusSeconds(60)
    fx.restart()
    val again = fx.fulfil("shop.database-host", fx.hostRequest("project"))
    assertEquals(again.phase, "Recovered")
    assertEquals(again.outputs("hostId"), "shop-database-host")
    assertEquals(fx.account.ids, Set("shop-database-host"))
  }

  test("a database host is refused for a class the provider does not know, in its own words") {
    val fx     = Databases()
    val status = fx.fulfil("bank.database-host", fx.hostRequest("project", "class" -> "colossal"))
    assertEquals(status.phase, "Failed")
    assertEquals(
      status.detail,
      Some("the class 'colossal' is not one of this provider's: large, small")
    )
    assertEquals(fx.account.ids, Set.empty[String])
  }

  test("what a database host was made with is not changed, and what may change is") {
    val fx    = Databases()
    val first = fx.fulfil("shop.database-host", fx.hostRequest("project"))
    val other =
      fx.fulfil(
        "shop.database-host",
        fx.hostRequest("project", "class" -> "large"),
        2L,
        Some(first)
      )
    assertEquals(other.phase, "Failed")
    val more =
      fx.fulfil("shop.database-host", fx.hostRequest("project", "replicas" -> "3"), 3L, Some(first))
    assertEquals(more.phase, "Ready")
    assertEquals(more.outputs("instances"), "2", "this cloud keeps one standby however many")
    assertEquals(more.outputs("readyInstances"), "2")
  }

  test("a host's outputs are written again within five minutes, and not while it is silent") {
    val fx     = Databases()
    val ask    = fx.hostRequest("project")
    val status = fx.fulfil("shop.database-host", ask)
    assert(!fx.f.again("shop.database-host", ask, status))
    fx.now = start.plusSeconds(300)
    assert(fx.f.again("shop.database-host", ask, status))
    fx.f.databases.silence("shop.database-host", quiet = true)
    assert(!fx.f.again("shop.database-host", ask, status))
  }

  test("failing backups are in the fulfilment, with why") {
    val fx = Databases()
    fx.fulfil("shop.database-host", fx.hostRequest("project")): Unit
    fx.f.databases.backupsFailing("shop.database-host", Some("the archive is full"))
    val status = fx.fulfil("shop.database-host", fx.hostRequest("project"))
    assertEquals(status.outputs("backups"), "failing")
    assertEquals(status.outputs("backupDetail"), "the archive is full")
  }

  test("a database is made once on its host, and found again") {
    val fx = Databases()
    fx.made()
    assertEquals(fx.servers.databases("shop-database-host"), Set("shop_reports"))
    val again = fx.fulfil("reports-database", fx.databaseRequest())
    assertEquals(again.phase, "Recovered")
    assertEquals(
      fx.fulfil("reports-database", fx.databaseRequest("elsewhere")).detail,
      Some("no database host 'elsewhere' was made here")
    )
  }

  test("a login is written once into its Secret, and one already there ends the login just made") {
    val fx = Databases()
    fx.made()
    val first = fx.fulfil("reports-database-credential", fx.loginRequest(1))
    assertEquals(first.phase -> first.credentialGeneration, "Ready" -> Some(1L))
    assertEquals(fx.held, "shop_reports_g1")
    assertEquals(fx.secrets.patches.toVector, Vector.empty)
    // Its service deleted and applied again: the request is new, the Secret is not.
    val again = fx.fulfil("reports-database-credential", fx.loginRequest(1))
    assertEquals(again.credentialGeneration, Some(1L))
    assertEquals(fx.held, "shop_reports_g1")
    assert(fx.admits("shop_reports_g1"))
    assert(!fx.admits("shop_reports_g1_2"), "the one offered and not written")
    fx.now = start.plusSeconds(3600)
    fx.f.tend(fx.loginRequest(1), again)
    assert(fx.admits("shop_reports_g1"), "nothing replaced it, so no grace ends it")
  }

  test("a replaced login is ended once the grace has passed, across a restart") {
    val fx = Databases()
    fx.made()
    val first = fx.fulfil("reports-database-credential", fx.loginRequest(1))
    fx.now = start.plusSeconds(60)
    val second = fx.fulfil("reports-database-credential", fx.loginRequest(2), 2L, Some(first))
    assertEquals(second.credentialGeneration, Some(2L))
    assertEquals(second.credentialReportedAt, Some(start.plusSeconds(60).toString))
    assertEquals(fx.held, "shop_reports_g2")
    fx.restart()
    fx.now = start.plusSeconds(79)
    fx.f.tend(fx.loginRequest(2), second)
    assert(fx.admits("shop_reports_g1"), "the grace has not passed")
    fx.now = start.plusSeconds(80)
    fx.f.tend(fx.loginRequest(2), second)
    assert(!fx.admits("shop_reports_g1"), "the grace has passed since the report")
    assert(fx.admits("shop_reports_g2"))
  }

  test("a login issued again inside the grace does not put off the end of the one before it") {
    // Two in a row is what a member does who knows one has leaked.
    val fx = Databases()
    fx.made()
    val first = fx.fulfil("reports-database-credential", fx.loginRequest(1))
    fx.now = start.plusSeconds(60)
    val second = fx.fulfil("reports-database-credential", fx.loginRequest(2), 2L, Some(first))
    fx.now = start.plusSeconds(70)
    val third = fx.fulfil("reports-database-credential", fx.loginRequest(3), 3L, Some(second))
    fx.restart()
    fx.now = start.plusSeconds(79)
    fx.f.tend(fx.loginRequest(3), third)
    assert(fx.admits("shop_reports_g1"), "the grace of the report that replaced it has not passed")
    fx.now = start.plusSeconds(80)
    fx.f.tend(fx.loginRequest(3), third)
    assert(!fx.admits("shop_reports_g1"), "it has, whatever was reported since")
    assert(fx.admits("shop_reports_g2"), "and the second has its own")
    fx.now = start.plusSeconds(90)
    fx.f.tend(fx.loginRequest(3), third)
    assert(!fx.admits("shop_reports_g2"))
    assert(fx.admits("shop_reports_g3"))
  }

  test("a role that is already there is refused unless it is this service's, and never adopted") {
    val fx = Databases()
    fx.made()
    fx.servers.foreign("shop-database-host", "cloud_admin")
    def ask(name: String, project: String) = fx.fulfil(
      s"$name-database",
      spec(CloudKinds.Database, "host" -> "shop-database-host", "name" -> name)
        .copy(subject = CloudSubject(project, "reports"))
    )
    val foreign = ask("cloud_admin", "shop")
    assertEquals(foreign.phase, "Failed")
    assert(foreign.detail.exists(_.contains("is not this service's")), foreign.toString)
    assert(!fx.servers.databases("shop-database-host").contains("cloud_admin"))
    fx.servers.stray("shop-database-host", "left_behind")
    assertEquals(ask("left_behind", "shop").phase, "Failed", "a database with no owner of its name")
    assertEquals(ask("shop_reports", "shop").phase, "Recovered", "its own is")
    assertEquals(ask("shop_reports", "games").phase, "Failed", "another project's is not")
  }

  test("a provider that stopped before it reported leaves a login that works in the Secret") {
    // models/cloud/database-credential.qnt, `namedByGeneration`: making the same login again
    // changes the password of the one the Secret holds.
    for step <- ScriptedDatabases.Step.values do
      val fx = Databases()
      fx.made()
      val first = fx.fulfil("reports-database-credential", fx.loginRequest(1))
      fx.f.databases.stopOnceAfter(step)
      intercept[ScriptedDatabases.ProviderStopped](
        fx.fulfil("reports-database-credential", fx.loginRequest(2), 2L, Some(first))
      )
      def works() =
        val secret = fx.secrets.held("ankka-shop" -> "reports-db-login")
        val login  = secret("ANKKA_DB_USER")
        assert(fx.admits(login), s"after $step: $login")
        assertEquals(
          fx.servers.passwords("shop-database-host" -> login),
          secret("ANKKA_DB_PASSWORD"),
          s"after $step"
        )
      works()
      fx.restart()
      val second = fx.fulfil("reports-database-credential", fx.loginRequest(2), 2L, Some(first))
      works()
      fx.now = start.plusSeconds(20)
      fx.f.tend(fx.loginRequest(2), second)
      works()
      assertEquals(
        fx.servers.logins("shop-database-host", "shop_reports").count(_.live),
        1,
        s"after $step every login but the one in the Secret is ended"
      )
  }

  test("a provider that stopped in the first login's making never ends one the Secret may hold") {
    for step <- ScriptedDatabases.Step.values do
      val fx = Databases()
      fx.made()
      fx.f.databases.stopOnceAfter(step)
      intercept[ScriptedDatabases.ProviderStopped](
        fx.fulfil("reports-database-credential", fx.loginRequest(1))
      )
      fx.restart()
      val status = fx.fulfil("reports-database-credential", fx.loginRequest(1))
      fx.now = start.plusSeconds(3600)
      fx.f.tend(fx.loginRequest(1), status)
      assert(fx.admits(fx.held), s"after $step: ${fx.held}")
  }

  test("a restore holds what was marked, and every login it carried is ended") {
    val fx = Databases()
    fx.made()
    fx.fulfil("reports-database-credential", fx.loginRequest(1)): Unit
    fx.servers.mark("shop-database-host", start.plusSeconds(10))
    fx.servers.createDatabase("shop-database-host", "shop_later", "shop/later")
    fx.now = start.plusSeconds(60)
    val restore =
      fx.hostRequest(
        "restore",
        "fromHost" -> "shop-database-host",
        "moment"   -> "2026-10-09T12:00:30Z"
      )
    val made = fx.fulfil("shop.database-host-r1", restore)
    assertEquals(made.phase, "Ready")
    assertEquals(made.outputs("reachedMoment"), start.plusSeconds(10).toString)
    assertEquals(fx.servers.databases("shop-database-host-r1"), Set("shop_reports"))
    assert(
      !fx.admits("shop_reports_g1", "shop-database-host-r1"),
      "ended before the host is said to be ready: a failed check and a rehearsal ask for no database"
    )
    val db = fx.fulfil("reports-database-r1", fx.databaseRequest("shop-database-host-r1"))
    assertEquals(db.phase, "Recovered")
    assert(!fx.admits("shop_reports_g1", "shop-database-host-r1"))
    assert(fx.admits("shop_reports_g1"), "on the host it was made on, it goes on working")
    // The login made there is not one it carried, however often the database is asked for.
    fx.secrets.held.clear()
    fx.fulfil("login-r1", fx.loginRequest(1, "shop-database-host-r1")): Unit
    fx.fulfil("reports-database-r1", fx.databaseRequest("shop-database-host-r1")): Unit
    assert(fx.admits(fx.held, "shop-database-host-r1"), fx.held)
  }

  test("a moment that cannot be reached is refused with the moments that can") {
    val fx = Databases()
    fx.made()
    fx.now = start.plusSeconds(60)
    for moment <- Vector("2026-10-09T11:59:59Z", "2026-10-09T12:02:00Z", "yesterday") do
      val status = fx.fulfil(
        "shop.database-host-r1",
        fx.hostRequest("restore", "fromHost" -> "shop-database-host", "moment" -> moment)
      )
      assertEquals(status.phase, "Failed", moment)
      assert(status.detail.exists(_.contains("2026-10-09T12:00:00Z to 2026-10-09T12:01:00Z")))
    assertEquals(
      fx.fulfil(
        "x",
        fx.hostRequest("restore", "fromHost" -> "nowhere", "moment" -> start.toString)
      ).detail,
      Some("no database host 'nowhere' was made here")
    )
  }

  private def reader(host: String) = spec(
    CloudKinds.DatabaseCredential,
    "host"       -> host,
    "database"   -> "shop_reports,shop_gone",
    "access"     -> "read",
    "secretName" -> "verify",
    "expiresAt"  -> "2026-10-09T13:00:00Z"
  )

  test("a read login is made only on a restore or a rehearsal, and ends when it says") {
    val fx = Databases()
    fx.made()
    assertEquals(
      fx.fulfil("verify", reader("shop-database-host")).detail,
      Some("a read login is made only on a restore or a rehearsal")
    )
    fx.servers.mark("shop-database-host", start)
    fx.fulfil(
      "shop.database-host-r1",
      fx.hostRequest("restore", "fromHost" -> "shop-database-host", "moment" -> start.toString)
    ): Unit
    val status = fx.fulfil("verify", reader("shop-database-host-r1"))
    assertEquals(status.phase, "Ready")
    val login = fx.secrets.held("ankka-shop" -> "verify")("ANKKA_DB_USER")
    fx.restart()
    fx.now = Instant.parse("2026-10-09T12:59:59Z")
    fx.f.tend(reader("shop-database-host-r1"), status)
    assert(fx.admits(login, "shop-database-host-r1"))
    fx.now = Instant.parse("2026-10-09T13:00:00Z")
    fx.f.tend(reader("shop-database-host-r1"), status)
    assert(!fx.admits(login, "shop-database-host-r1"))
  }

  test("two projects' read logins on one restored host are two, and neither ends the other's") {
    // A restore of the shared host is checked for every project on it at once.
    val fx = Databases()
    fx.made()
    fx.servers.mark("shop-database-host", start)
    fx.fulfil(
      "shop.database-host-r1",
      fx.hostRequest("restore", "fromHost" -> "shop-database-host", "moment" -> start.toString)
    ): Unit
    val shop  = reader("shop-database-host-r1")
    val games = shop.copy(
      subject = CloudSubject("games"),
      parameters = shop.parameters + ("secretName" -> "verify-games")
    )
    val asked = fx.fulfil("verify", shop)
    val mine  = fx.secrets.held("ankka-shop" -> "verify")
    assertEquals(fx.fulfil("verify-games", games).phase, "Ready")
    val theirs = fx.secrets.held("ankka-shop" -> "verify-games")
    assertNotEquals(mine("ANKKA_DB_USER"), theirs("ANKKA_DB_USER"))
    fx.now = Instant.parse("2026-10-09T13:00:00Z")
    fx.f.tend(shop, asked)
    assert(!fx.admits(mine("ANKKA_DB_USER"), "shop-database-host-r1"))
    assert(fx.admits(theirs("ANKKA_DB_USER"), "shop-database-host-r1"))
  }

  test("a provider written before the database kinds fails each, naming the kind and itself") {
    val fx = Databases(without =
      Set(CloudKinds.DatabaseHost, CloudKinds.Database, CloudKinds.DatabaseCredential)
    )
    for (name, s) <- everyDatabaseKind do
      assertEquals(
        fx.fulfil(name, s).detail,
        Some(s"kind ${s.kind} is not implemented by scripted 0.1.0")
      )
  }

  test("a rehearsal's host is removed when it is asked to go, and the count says whose it was") {
    val fx = Databases()
    fx.made()
    fx.servers.mark("shop-database-host", start)
    def rehearsal(remove: String) = fx.hostRequest(
      "rehearsal",
      "fromHost"  -> "shop-database-host",
      "moment"    -> start.toString,
      "expiresAt" -> "2026-10-10T12:00:00Z",
      "remove"    -> remove
    )
    val running = fx.fulfil("shop.database-host-x1", rehearsal("false"))
    assertEquals(running.phase, "Ready")
    fx.restart()
    val gone = fx.fulfil("shop.database-host-x1", rehearsal("true"), 2L, Some(running))
    assertEquals(gone.phase, "Removed")
    assertEquals(fx.account.ids, Set("shop-database-host"))
    assertEquals(fx.account.removalsByPurpose, Map("rehearsal" -> 1))
    // Told again, it is still gone, and nothing more is removed.
    assertEquals(fx.fulfil("shop.database-host-x1", rehearsal("true"), 3L).phase, "Removed")
    assertEquals(fx.account.removalsByPurpose, Map("rehearsal" -> 1))
  }

  for purpose <- Vector("project", "restore", "shared") do
    test(s"the cloud provider removes a host made for a rehearsal and no other: $purpose") {
      val fx = Databases()
      fx.made()
      fx.servers.mark("shop-database-host", start)
      val origin =
        if purpose != "restore" then Vector.empty
        else Vector("fromHost" -> "shop-database-host", "moment" -> start.toString)
      // On a host that is there, and on one only asked for; by either of the two words.
      val standing = s"hand.database-host-$purpose"
      val made     = fx.fulfil(standing, fx.hostRequest(purpose, origin*))
      assertEquals(made.phase, "Ready")
      val before = fx.account.ids
      for
        name  <- Vector(standing, s"never.database-host-$purpose")
        words <- Vector("remove" -> "true", "expiresAt" -> "2020-01-01T00:00:00Z")
      do
        val refused = fx.fulfil(name, fx.hostRequest(purpose, (origin :+ words)*), 2L, Some(made))
        assertEquals(refused.phase, "Failed", words.toString)
        assertEquals(
          refused.detail,
          Some("only a database host made for a rehearsal is removed")
        )
      assertEquals(fx.account.ids, before)
      assertEquals(fx.account.removalsByPurpose, Map.empty[String, Int])
    }

  test("an expired rehearsal's host is removed with no removal asked, after a restart") {
    val fx = Databases()
    fx.made()
    fx.servers.mark("shop-database-host", start)
    val ask = fx.hostRequest(
      "rehearsal",
      "fromHost"  -> "shop-database-host",
      "moment"    -> start.toString,
      "expiresAt" -> "2026-10-09T13:00:00Z",
      "remove"    -> "false"
    )
    val running = fx.fulfil("shop.database-host-x1", ask)
    fx.restart()
    fx.now = Instant.parse("2026-10-09T12:59:59Z")
    val fresh = running.copy(outputs = running.outputs + ("reportedAt" -> fx.now.toString))
    assert(!fx.f.again("shop.database-host-x1", ask, fresh), "it has not expired")
    fx.now = Instant.parse("2026-10-09T13:00:00Z")
    assert(fx.f.again("shop.database-host-x1", ask, fresh), "it is looked at again unasked")
    assertEquals(fx.fulfil("shop.database-host-x1", ask, 1L, Some(fresh)).phase, "Removed")
    assertEquals(fx.account.ids, Set("shop-database-host"))
    assertEquals(fx.account.removalsByPurpose, Map("rehearsal" -> 1))
  }
