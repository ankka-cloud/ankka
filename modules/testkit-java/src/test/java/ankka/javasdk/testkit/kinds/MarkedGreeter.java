package ankka.javasdk.testkit.kinds;

import ankka.javasdk.annotations.RefusesActingServices;
import ankka.javasdk.bridge.TestAcls;
import ankka.javasdk.grpc.GrpcEndpoint;
import ankka.javasdk.http.Acl;
import ankka.javasdk.http.Acting;
import io.grpc.ServiceDescriptor;

/** {@link Greeter}'s methods for a signed-in person, one marked as only reading (feature 073). */
public class MarkedGreeter extends GrpcEndpoint {

  /** Two of its methods: a service definition's every method needs a handler. */
  static final ServiceDescriptor SERVICE =
      ServiceDescriptor.newBuilder("test.Greeter")
          .addMethod(Greeter.HELLO)
          .addMethod(Greeter.FIND)
          .build();

  public MarkedGreeter() {
    super(SERVICE);
    onlyReading(() -> unary(Greeter.HELLO, name -> "hello " + who()));
    unary(Greeter.FIND, name -> "found by " + who());
  }

  private String who() {
    var person = principal().orElseThrow();
    return person.subject()
        + person.acting().map(Acting::reference).map(r -> " for " + r).orElse("");
  }

  @Override
  protected Acl acl() {
    return TestAcls.tokens();
  }

  /** One method answered to the person alone, though it only reads. */
  public static class Refusing extends GrpcEndpoint {
    public Refusing() {
      super(SERVICE);
      onlyReading(
          () -> {
            refusingActingServices(() -> unary(Greeter.HELLO, name -> "hello"));
            unary(Greeter.FIND, name -> "found");
          });
    }

    @Override
    protected Acl acl() {
      return TestAcls.tokens();
    }
  }

  /** One method that a leave that allows changes opens (feature 074), and one it does not. */
  public static class Changing extends GrpcEndpoint {
    public Changing() {
      super(SERVICE);
      changingForPerson(() -> unary(Greeter.HELLO, name -> "changed"));
      unary(Greeter.FIND, name -> "found");
    }

    @Override
    protected Acl acl() {
      return TestAcls.tokens();
    }
  }

  /** The mark on the class is every method's. */
  @RefusesActingServices
  public static class Alone extends GrpcEndpoint {
    public Alone() {
      super(SERVICE);
      onlyReading(() -> unary(Greeter.HELLO, name -> "hello"));
      unary(Greeter.FIND, name -> "found");
    }

    @Override
    protected Acl acl() {
      return TestAcls.tokens();
    }
  }
}
