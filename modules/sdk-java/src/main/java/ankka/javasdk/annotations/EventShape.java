package ankka.javasdk.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The shape of each event's data on an {@link Sse} route, in the service's OpenAPI document: a type
 * the codec writes, or JSON Schema as text. Events of several shapes are one sealed interface.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface EventShape {
  /** The type whose shape the data has; {@code Void.class}, the default, names none. */
  Class<?> value() default Void.class;

  /** The data's shape as JSON Schema, a JSON object; empty, the default, names none. */
  String schema() default "";
}
