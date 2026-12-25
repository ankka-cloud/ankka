package ankka.javasdk.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * A route that answers for its caller, in the service's OpenAPI document (feature 073): what it
 * returns is the business of the person who asked. Written as {@code x-ankka-answers-for-caller};
 * it changes nothing the route does. On a class, every route of the endpoint does.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface AnswersForCaller {}
