package shoppingcart.application

import ankka.core.*
import ankka.core.Serializers.given
import ankka.sdk.*

/**
 * Records a checkout time on a cart when its timer is due: how the platform's own suites see a
 * timer set by a deployed service fire, and which service's database it was kept in (feature 071).
 * Safe to repeat, as a timer's handler must be. Registered only with `CART_REMINDERS=on`.
 */
final class CartReminders(context: TimedActionContext) extends TimedAction:

  private val client = context.componentClient

  def remind(cartId: String): Effect =
    client
      .forKeyValueEntity(EntityId(cartId))
      .call(CheckoutLog.record)
      .invoke(System.currentTimeMillis()): Unit
    effects.done()

object CartReminders extends TimedAction.Companion[CartReminders](ComponentId("cart-reminders")):
  def create(context: TimedActionContext) = new CartReminders(context)

  val remind = handler("remind")(_.remind)
