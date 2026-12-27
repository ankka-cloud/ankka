package ankka.javasdk.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * A route that a service acting for a person may change something at (feature 074), under a leave
 * that allows changes and names this service. The mark is the author's word that the handler decides
 * what the person may change by who the principal is, as it does for the person's own request. A
 * read-only leave is refused, and the person's own token is admitted as before. It is also written
 * in the service's OpenAPI document. On a class, every route of the endpoint, or every method of a
 * gRPC endpoint, is marked.
 *
 * <p>A route marked so cannot also be {@link OnlyReads} or {@link RefusesActingServices}, and the
 * service does not start with one that is. An {@code @Socket} route and an MCP endpoint cannot be
 * marked.
 */
@Documented
@Inherited
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface ChangesForPerson {}
