package ankka.javasdk.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * A route that only reads, whatever its method (feature 073): a search that is a {@code POST}, say.
 * A service acting for a person under a read-only leave is admitted on a {@code GET} and on a route
 * marked so; the mark is the author's word that the handler changes nothing. It is also written in
 * the service's OpenAPI document. On a class, every route of the endpoint, or every method of a gRPC
 * endpoint, only reads.
 *
 * <p>On an {@code @Socket} route it has no effect: a read-only leave opens no socket. An MCP
 * endpoint cannot be marked.
 */
@Documented
@Inherited
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface OnlyReads {}
