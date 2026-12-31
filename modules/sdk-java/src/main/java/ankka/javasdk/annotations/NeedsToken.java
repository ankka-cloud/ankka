package ankka.javasdk.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Says in the service's OpenAPI document that a route needs a bearer token, for an ACL that asks for
 * one in a function of its own, which the document cannot read. On a class, every route of the
 * endpoint does. It only says so: the ACL still decides who is let in, and an ACL that allows all
 * contradicts it.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface NeedsToken {}
