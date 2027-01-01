package ankka.javasdk.testkit.docs;

import static org.junit.jupiter.api.Assertions.assertEquals;

import ankka.javasdk.cart.LineItem;
import ankka.javasdk.cart.ShoppingCart;
import ankka.javasdk.testkit.EventSourcedTestKit;
// docs:start log-capturing
import ankka.javasdk.testkit.LogCapturing;
// docs:end log-capturing
import org.junit.jupiter.api.Test;
// docs:start log-capturing
import org.junit.jupiter.api.extension.ExtendWith;

@ExtendWith(LogCapturing.class)
class QuietCartTest {
  // docs:end log-capturing

  @Test
  void anItemIsAdded() {
    var kit = EventSourcedTestKit.of(ShoppingCart.class);
    kit.call(ShoppingCart::addItem, new LineItem("p1", "Pen", 1));
    assertEquals(1, kit.state().items().size());
  }
}
