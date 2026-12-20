package shoppingcart.api

import ankka.core.{Done, EntityId}
import ankka.http.*
import ankka.sdk.{ComponentClient, TimerScheduler}
import shoppingcart.application.{CartReminders, CheckoutLog}

import scala.concurrent.duration.DurationInt

/**
 * Sets a reminder of a cart a few seconds from now, and says when it fired: zero until it has. Not
 * part of the cart's domain; the platform's own suites read a deployed service's timers here, with
 * `CART_REMINDERS=on`.
 */
final class RemindersEndpoint(client: ComponentClient, timers: () => TimerScheduler)
    extends HttpEndpoint("/reminders"):

  val acl: Acl = Acl.allowCallers(Callers.self)

  post("/{cartId}") { (cartId: String) =>
    timers().createSingleTimer(
      s"remind-$cartId",
      5.seconds,
      CartReminders.remind.deferred(cartId)
    )
    Done: Done
  }

  get("/{cartId}") { (cartId: String) =>
    client.forKeyValueEntity(EntityId(cartId)).call(CheckoutLog.get).invoke().at.toString
  }
