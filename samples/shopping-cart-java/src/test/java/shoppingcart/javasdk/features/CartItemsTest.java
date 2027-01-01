package shoppingcart.javasdk.features;

import org.junit.platform.suite.api.ConfigurationParameter;
import org.junit.platform.suite.api.IncludeEngines;
import org.junit.platform.suite.api.SelectFile;
import org.junit.platform.suite.api.Suite;

// docs:start suite
/** The cart's `items.feature`, each scenario a JUnit test, run by Cucumber. */
@Suite
@IncludeEngines("cucumber")
@SelectFile("../shopping-cart/features/cart/items.feature")
@ConfigurationParameter(key = "cucumber.glue", value = "shoppingcart.javasdk.features")
@ConfigurationParameter(key = "cucumber.publish.quiet", value = "true")
public class CartItemsTest {}
// docs:end suite
