package ankka.javasdk.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * A route that refuses a service acting for a person, whatever its leave allows, and admits the
 * person's own token as before (feature 073): one that must be answered to the person and nobody
 * else. On a class, every route of the endpoint does, or every method of a gRPC or MCP endpoint.
 */
@Documented
@Inherited
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface RefusesActingServices {}
