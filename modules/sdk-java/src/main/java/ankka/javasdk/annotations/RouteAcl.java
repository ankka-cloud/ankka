package ankka.javasdk.annotations;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Who may call this one route, in place of the endpoint's {@code acl()}: the name of a method of
 * the endpoint that takes nothing and returns an {@code Acl}.
 *
 * <pre>{@code
 * @Delete("/carts/{cartId}")
 * @RouteAcl("support")
 * public Done purge(String cartId) { ... }
 *
 * private Acl support() {
 *   return Acl.allowCallers(Callers.service("support"));
 * }
 * }</pre>
 *
 * <p>The rule replaces the endpoint's for the route and adds nothing to it. The method is asked once,
 * when the service starts; a name that is no such method stops the start.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface RouteAcl {
  /** The method's name. */
  String value();
}
