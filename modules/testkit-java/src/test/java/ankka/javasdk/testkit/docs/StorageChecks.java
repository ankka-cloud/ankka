package ankka.javasdk.testkit.docs;

import static java.nio.charset.StandardCharsets.UTF_8;

import ankka.javasdk.storage.BucketExposure;
import ankka.javasdk.storage.ObjectInfo;
import ankka.javasdk.testkit.AnkkaTestKit;
import java.util.Optional;

/** The storage page's test, through the Java kit. */
public final class StorageChecks {

  private StorageChecks() {}

  // docs:start kit
  /** Seeds the store the service reads through the kit, and reads back what it holds. */
  static Optional<String> seeded(AnkkaTestKit kit) {
    kit.declareBucket("photos", BucketExposure.PUBLIC);
    kit.storage().bucket("photos").putBytes("a/b.png", "png".getBytes(UTF_8), "image/png");
    return kit.storage().bucket("photos").stat("a/b.png").map(ObjectInfo::contentType);
  }
  // docs:end kit
}
