package shoppingcart.javasdk.features;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ankka.javasdk.testkit.AnkkaTestKit;
import io.cucumber.java.AfterAll;
import io.cucumber.java.BeforeAll;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import java.io.IOException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;
import java.util.regex.Pattern;
import shoppingcart.javasdk.Main;

/** The steps of `items.feature`: one instance per scenario, and one service for them all. */
public class CartItemsSteps {

  // docs:start service
  private static AnkkaTestKit kit;

  @BeforeAll
  public static void startService() {
    kit = AnkkaTestKit.start(Main.service());
  }

  @AfterAll
  public static void stopService() {
    if (kit != null) kit.close();
  }

  // docs:end service

  /** A cart no other scenario uses. */
  private final String cart = "/carts/cart-" + UUID.randomUUID();

  /** The answer to the last request a `When` step made. */
  private HttpResponse<String> last;

  @Given("an empty cart")
  public void anEmptyCart() {}

  // docs:start steps
  @Given("a cart holding {int} of {string}")
  public void aCartHolding(int quantity, String product) throws Exception {
    assertEquals(204, add(quantity, product).statusCode());
  }

  @When("the customer adds {int} of {string}")
  public void adds(int quantity, String product) throws Exception {
    last = add(quantity, product);
  }

  @Then("the cart holds {int} of {string}")
  public void holds(int quantity, String product) throws Exception {
    assertEquals(quantity, quantityOf(product));
  }

  // docs:end steps

  @Given("a cart holding {int} of {string} and {int} of {string}")
  public void aCartHoldingTwo(int q1, String p1, int q2, String p2) throws Exception {
    aCartHolding(q1, p1);
    aCartHolding(q2, p2);
  }

  @When("the customer removes {string}")
  public void removes(String product) throws Exception {
    last = send("DELETE", cart + "/items/" + id(product), "");
  }

  @Then("the cart holds {int} item(s) in total")
  public void holdsInTotal(int total) throws Exception {
    assertEquals(String.valueOf(total), send("GET", cart + "/total", "").body().trim());
  }

  @Then("the cart is empty")
  public void isEmpty() throws Exception {
    var body = send("GET", cart, "").body();
    assertTrue(body.contains("\"items\":[]"), body);
  }

  @Then("the addition is refused because the quantity is not positive")
  public void notPositive() {
    refused(400, "quantity must be greater than zero");
  }

  @Then("the removal is refused because the cart does not hold the product")
  public void notHeld() {
    refused(404, "cart does not contain");
  }

  private void refused(int status, String words) {
    assertEquals(status, last.statusCode(), last.body());
    assertTrue(last.body().contains(words), last.body());
  }

  private HttpResponse<String> add(int quantity, String product) throws Exception {
    var item =
        "{\"productId\":\"%s\",\"name\":\"%s\",\"quantity\":%d}"
            .formatted(id(product), product, quantity);
    return send("POST", cart + "/items", item);
  }

  private int quantityOf(String product) throws Exception {
    var answer = send("GET", cart, "");
    assertEquals(200, answer.statusCode(), answer.body());
    var line =
        Pattern.compile(
                "\"productId\":\"" + id(product) + "\",\"name\":\"[^\"]*\",\"quantity\":(\\d+)")
            .matcher(answer.body());
    return line.find() ? Integer.parseInt(line.group(1)) : 0;
  }

  private static String id(String product) {
    return product.toLowerCase().replaceAll("[^a-z0-9]+", "-");
  }

  private static HttpResponse<String> send(String method, String path, String json)
      throws IOException, InterruptedException {
    var request =
        HttpRequest.newBuilder(kit.http().resolve(path))
            .header("Content-Type", "application/json")
            .method(method, HttpRequest.BodyPublishers.ofString(json))
            .build();
    return kit.httpClient().send(request, HttpResponse.BodyHandlers.ofString());
  }
}
