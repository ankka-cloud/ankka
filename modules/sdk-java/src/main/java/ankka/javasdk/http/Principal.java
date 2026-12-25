package ankka.javasdk.http;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Who an {@link Acl#authenticate} function admitted. {@code acting} is the service that sent the
 * request for this person, under a leave of theirs (feature 073): empty when the person sent it
 * themselves, and for a machine or a client key.
 */
public record Principal(
    String subject,
    Optional<String> name,
    Optional<String> email,
    boolean emailVerified,
    Set<String> roles,
    Map<String, String> claims,
    Optional<String> issuer,
    Optional<Acting> acting) {

  /** A principal nobody acts for. */
  public Principal(
      String subject,
      Optional<String> name,
      Optional<String> email,
      boolean emailVerified,
      Set<String> roles,
      Map<String, String> claims,
      Optional<String> issuer) {
    this(subject, name, email, emailVerified, roles, claims, issuer, Optional.empty());
  }

  /** A principal known only by its subject. */
  public static Principal of(String subject) {
    return new Principal(
        subject, Optional.empty(), Optional.empty(), false, Set.of(), Map.of(), Optional.empty());
  }
}
