package ankka.javasdk.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * A header a handler reads through {@code Request}, in the service's OpenAPI document. A parameter
 * bound with {@link Header} is known already and is not named again. On a class, every route of the
 * endpoint reads it. {@code Accept}, {@code Content-Type} and {@code Authorization} are refused: the
 * document says them by its content types and its security.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
@Repeatable(ReadsHeader.List.class)
public @interface ReadsHeader {
  String name();

  /**
   * What it is read as: {@code String}, {@code Integer}, {@code Long}, {@code Double}, {@code
   * Boolean} or {@code UUID}. {@code String} by default.
   */
  Class<?> type() default String.class;

  /** Whether it must be sent; {@code false} by default. */
  boolean required() default false;

  /** Several {@code @ReadsHeader} on one element. */
  @Documented
  @Retention(RetentionPolicy.RUNTIME)
  @Target({ElementType.TYPE, ElementType.METHOD})
  @interface List {
    ReadsHeader[] value();
  }
}
