package ankka.grpc

import ankka.core.{CommandError, ErrorCode}
import ankka.fixtures.v1.cart.*
import ankka.http.*
import com.typesafe.config.ConfigFactory
import io.grpc.stub.MetadataUtils
import io.grpc.{ClientInterceptors, Metadata, Status}

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import scala.util.Try

/**
 * A service acting for a person at a gRPC method (feature 073): the method is refused under a
 * read-only leave unless its author marked it as only reading, in the words an HTTP route uses.
 */
class ActingAdmissionSuite extends munit.FunSuite:

  private val issuer = "https://api.example.test"
  private val signer = MachineTokenSigner()
  private val seen   = AtomicReference[Option[Principal]](None)

  private val people =
    Acl.Authenticate(c => AuthDecision.Allow(Principal("ada", acting = c.leave.map(_.acting))))

  private final class Carts extends GrpcEndpoint(CartServiceGrpc.SERVICE):
    val acl: Acl = people
    onlyReading {
      unary(CartServiceGrpc.METHOD_GET_CART) { request =>
        seen.set(call.principal)
        Cart(request.cartId)
      }
    }
    unary(CartServiceGrpc.METHOD_ADD_ITEM)(request => Cart(request.cartId))

  /** Every method refuses an acting service, by the endpoint's own word. */
  private final class Orders extends GrpcEndpoint(OrderServiceGrpc.SERVICE):
    val acl: Acl                        = people
    override def onlyReads: Boolean     = true
    override def refusesActing: Boolean = true
    unary(OrderServiceGrpc.METHOD_GET_ORDER)(_ => Order())

  private def outcome(
      headers: Seq[(String, String)],
      standing: ActingStanding = ActingStanding(),
      carts: => GrpcEndpoint = new Carts,
      counts: Option[ChangeCounts] = None
  )(call: io.grpc.Channel => Any): (Status.Code, String) =
    val plain  = GrpcServer.at("127.0.0.1", 0)()
    val server = counts
      .fold(plain)(plain.withChangeCounts)
      .withMachines(MachineTokens.withKeys(issuer, Map(signer.kid -> signer.publicKey)))
      .withActing(ActingSource.fixed(standing))
    server.serve(Vector(carts, new Orders), "127.0.0.1", 0, ConfigFactory.load())
    val channel = GrpcChannels.plaintext(server.boundPort.getOrElse(fail("not bound")))
    try
      val metadata = Metadata()
      headers.foreach((k, v) =>
        metadata.put(Metadata.Key.of(k, Metadata.ASCII_STRING_MARSHALLER), v)
      )
      val carrying =
        ClientInterceptors.intercept(channel, MetadataUtils.newAttachHeadersInterceptor(metadata))
      Try(call(carrying)).fold(
        failure =>
          val status = Status.fromThrowable(failure)
          (status.getCode, Option(status.getDescription).getOrElse(""))
        ,
        _ => (Status.Code.OK, "")
      )
    finally
      channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS): Unit
      server.stop()

  private def get(carrying: io.grpc.Channel) =
    CartServiceGrpc.blockingStub(carrying).getCart(GetCartRequest("c1"))
  private def add(carrying: io.grpc.Channel) =
    CartServiceGrpc.blockingStub(carrying).addItem(AddItemRequest("c1"))
  private def order(carrying: io.grpc.Channel) =
    OrderServiceGrpc.blockingStub(carrying).getOrder(GetOrderRequest())

  private def bearer(organizations: Option[Vector[String]] = None) =
    val leave = MachineTokenSigner.leave(organizations = organizations)
    Seq(
      "authorization" -> s"Bearer ${signer.sign(signer.leaveClaims(issuer, leave = Some(leave)))}"
    )

  private val denied = Status.Code.PERMISSION_DENIED

  test("a method marked as only reading is opened under a read-only leave, and says who acts") {
    seen.set(None)
    assertEquals(outcome(bearer())(get)._1, Status.Code.OK)
    assertEquals(
      seen.get.map(p => (p.subject, p.acting)),
      Some(("ada", Some(Acting("meetings", "smith", "leave-1", "meeting-42", "read"))))
    )
  }

  test("a method that is not marked is refused, saying the leave is read only") {
    assertEquals(outcome(bearer())(add), (denied, "the leave is read only"))
    assertEquals(outcome(Nil)(add)._1, Status.Code.OK, "the person's own credential opens it")
  }

  test("a method that refuses acting services refuses one, and is open to the person") {
    assertEquals(
      outcome(bearer())(order),
      (denied, "this route admits no service acting for a person")
    )
    assertEquals(outcome(Nil)(order)._1, Status.Code.OK)
  }

  test("a refusal of an acting service is final, whatever else the acl admits, in either order") {
    val leave = VerifiedLeave(
      "ada",
      None,
      "https://auth.example.test",
      Acting("meetings", "smith", "leave-1", "meeting-42", "read"),
      None,
      java.time.Instant.now().plusSeconds(300)
    )
    val asks = SimpleRequestContext(
      "POST",
      "/carts/add",
      QueryParams.empty,
      Vector.empty,
      None,
      caller = Caller.Service("meetings", "smith"),
      leave = Some(leave)
    )
    val smith     = Acl.allowCallers(Callers.service("meetings", "smith"))
    val admission = new ankka.grpc.Admission(
      tls = false,
      ankka.runtime.RotatingTls.Identity("shop", "orders")
    )
    val writes = RouteFacts("carts/add", reads = false, refusesActing = false)
    Vector(Acl.anyOf(people, smith), Acl.anyOf(smith, people)).foreach { acl =>
      assertEquals(
        admission.decide(acl, asks, writes).left.map(_._1.getDescription),
        Left("the leave is read only")
      )
      // The same workload asking as itself, with no such token.
      val itself = asks.copy(leave = None)
      assert(admission.decide(Acl.anyOf(smith, people), itself, writes).isRight)
    }
  }

  // ── a leave that allows changes (feature 074) ─────────────────────────────

  private val here = ankka.sdk.ServiceRef("shop", "orders")

  private final class Confirms extends GrpcEndpoint(CartServiceGrpc.SERVICE):
    val acl: Acl = people
    unary(CartServiceGrpc.METHOD_GET_CART)(request => Cart(request.cartId))
    changingForPerson {
      unary(CartServiceGrpc.METHOD_ADD_ITEM) { request =>
        seen.set(call.principal)
        Cart(request.cartId)
      }
    }

  private def changing(services: String*) =
    val leave = MachineTokenSigner.leave("change", services = Some(services.toVector))
    Seq(
      "authorization" -> s"Bearer ${signer.sign(signer.leaveClaims(issuer, leave = Some(leave)))}"
    )

  test("a method marked as changing for a person is opened by a leave that names the service") {
    seen.set(None)
    val standing = ActingStanding(self = Some(here))
    def at(headers: Seq[(String, String)])(call: io.grpc.Channel => Any) =
      outcome(headers, standing, new Confirms)(call)
    assertEquals(at(changing("shop/orders"))(add)._1, Status.Code.OK)
    assertEquals(
      seen.get.flatMap(_.acting).map(a => (a.allowsChanges, a.services)),
      Some((true, Vector(here)))
    )
    assertEquals(
      at(changing("shop/orders"))(get),
      (denied, "this route is not marked as changing for a person")
    )
    assertEquals(at(changing("shop/stock"))(add), (denied, "the leave does not name this service"))
    assertEquals(at(bearer())(add), (denied, "the leave is read only"))
  }

  test("a method whose marks contradict each other keeps the service from starting") {
    final class Both extends GrpcEndpoint(OrderServiceGrpc.SERVICE):
      val acl: Acl                    = people
      override def onlyReads: Boolean = true
      changingForPerson(unary(OrderServiceGrpc.METHOD_GET_ORDER)(_ => Order()))
    val problem = intercept[IllegalArgumentException](GrpcServer.validate(Vector(new Both)))
    assert(
      problem.getMessage.contains("is marked as only reading and as changing for a person"),
      problem.getMessage
    )
  }

  test("the organization's refusal and the leave's reach hold for a method") {
    assertEquals(
      outcome(bearer(), ActingStanding(Some("acme"), refused = true))(get),
      (denied, "this organization refuses acting for people")
    )
    assertEquals(
      outcome(bearer(Some(Vector("globex"))), ActingStanding(Some("acme")))(get),
      (denied, "the leave does not reach this organization")
    )
    assertEquals(
      outcome(bearer(Some(Vector("acme"))), ActingStanding(Some("acme")))(get)._1,
      Status.Code.OK
    )
  }

  /** One method marked as changing for a person, which answers as the cart's id says. */
  private final class Changing extends GrpcEndpoint(CartServiceGrpc.SERVICE):
    val acl: Acl = people
    unary(CartServiceGrpc.METHOD_GET_CART)(request => Cart(request.cartId))
    changingForPerson {
      unary(CartServiceGrpc.METHOD_ADD_ITEM) { request =>
        request.cartId match
          case "missing" => throw CommandError("no such cart", ErrorCode.NotFound)
          case "closed"  => throw CommandError("the cart is closed", ErrorCode.Conflict)
          case "broken"  => throw IllegalStateException("broken")
          case "blank"   => throw CommandError("no cart", ErrorCode.BadRequest)
          case id        => Cart(id)
      }
    }

  test("what a marked method answers under a leave that allows changes is counted by its status") {
    val leave = MachineTokenSigner.leave(allows = "change", services = Some(Vector("shop/orders")))
    val token = signer.sign(signer.leaveClaims(issuer, leave = Some(leave)))
    val under = Seq("authorization" -> s"Bearer $token")
    val named = ActingStanding(self = Some(ankka.sdk.ServiceRef("shop", "orders")))

    val counts                                     = ChangeCounts()
    def add(id: String)(carrying: io.grpc.Channel) =
      CartServiceGrpc.blockingStub(carrying).addItem(AddItemRequest(id))
    def asked(call: io.grpc.Channel => Any) =
      outcome(under, named, new Changing, Some(counts))(call)._1
    assertEquals(asked(add("c1")), Status.Code.OK)
    assertEquals(asked(add("missing")), Status.Code.NOT_FOUND)
    assertEquals(asked(add("closed")), Status.Code.FAILED_PRECONDITION)
    assertEquals(asked(add("broken")), Status.Code.INTERNAL)
    assertEquals(asked(add("blank")), Status.Code.INVALID_ARGUMENT)
    // Neither marked: refused by the leave's rules, and counted as that.
    assertEquals(asked(get), denied)
    assertEquals(outcome(Nil, named, new Changing, Some(counts))(add("c1"))._1, Status.Code.OK)

    // A call is counted as it ends, which its caller may hear of first.
    var seen     = (0L, 0L)
    val deadline = System.nanoTime() + 5_000_000_000L
    while seen != (1L, 3L) && System.nanoTime() < deadline do
      counts.report { totals =>
        seen = (totals.map(_.answered).sum, totals.map(_.refused).sum)
        false
      }
      Thread.sleep(10)
    assertEquals(seen, (1L, 3L))
  }

  // ── a request still being sent when the token ends ────────────────────────

  private val applied = java.util.concurrent.ConcurrentLinkedQueue[Int]()

  private final class Imports extends GrpcEndpoint(CartStreamsGrpc.SERVICE):
    import org.apache.pekko.stream.scaladsl.Source
    val acl: Acl = people
    changingForPerson {
      clientStream(CartStreamsGrpc.METHOD_IMPORT_ITEMS) { requests =>
        requests.foreach(item => applied.add(item.quantity): Unit)
        ImportSummary(applied.size)
      }
      serverStream(CartStreamsGrpc.METHOD_WATCH_CART) { _ =>
        applied.add(0)
        Source.empty[Cart]
      }
      bidiStream(CartStreamsGrpc.METHOD_CONVERSE) { requests =>
        requests.foreach(line => applied.add(line.sequence): Unit)
        Source.empty[Line]
      }
    }

  private final class Applying extends GrpcEndpoint(CartServiceGrpc.SERVICE):
    val acl: Acl = people
    changingForPerson {
      unary(CartServiceGrpc.METHOD_GET_CART)(request => Cart(request.cartId))
      unary(CartServiceGrpc.METHOD_ADD_ITEM) { request =>
        applied.add(request.quantity)
        Cart(request.cartId)
      }
    }

  /** Applies an upload whole, once its end is read; `slow` waits before it reads the end. */
  private final class Whole(slow: Long = 0) extends GrpcEndpoint(CartStreamsGrpc.SERVICE):
    import org.apache.pekko.stream.scaladsl.Source
    val acl: Acl = people
    changingForPerson {
      clientStream(CartStreamsGrpc.METHOD_IMPORT_ITEMS) { requests =>
        val first = requests.next()
        Thread.sleep(slow)
        (first +: requests.toVector).foreach(item => applied.add(item.quantity): Unit)
        ImportSummary(applied.size)
      }
      serverStream(CartStreamsGrpc.METHOD_WATCH_CART)(_ => Source.empty[Cart])
      bidiStream(CartStreamsGrpc.METHOD_CONVERSE)(_ => Source.empty[Line])
    }

  /**
   * Sends `first`, waits until the token is over, then sends `late` and ends the stream, unless it
   * was `whole` before the wait; what the call ended as.
   */
  private def late[A, B](
      endpoint: => GrpcEndpoint,
      method: io.grpc.MethodDescriptor[A, B],
      first: Option[A],
      late: Option[A],
      whole: Boolean = false
  ): (Status.Code, String) =
    applied.clear()
    // Over, with the minute for clocks, four to five seconds from now.
    val token = signer.sign(
      signer.leaveClaims(
        issuer,
        now = java.time.Instant.now().minusSeconds(115),
        lifetime = 60,
        leave =
          Some(MachineTokenSigner.leave(allows = "change", services = Some(Vector("shop/core"))))
      )
    )
    outcome(
      Seq("authorization" -> s"Bearer $token"),
      ActingStanding(self = Some(ankka.sdk.ServiceRef("shop", "core"))),
      endpoint
    ) { carrying =>
      val done = scala.concurrent.Promise[Unit]()
      // Called as a stream whatever the method is: grpc-java otherwise keeps the headers of a call
      // with one request until the request is sent, and the call would arrive after the token ended.
      val sending = method.toBuilder.setType(io.grpc.MethodDescriptor.MethodType.BIDI_STREAMING)
      val call    = carrying.newCall(sending.build(), io.grpc.CallOptions.DEFAULT)
      call.start(
        new io.grpc.ClientCall.Listener[B]:
          override def onClose(status: Status, trailers: Metadata): Unit =
            if status.isOk then done.trySuccess(()): Unit
            else done.tryFailure(status.asException): Unit
        ,
        Metadata()
      )
      call.request(2)
      first.foreach(call.sendMessage)
      if whole then call.halfClose()
      Thread.sleep(6000)
      late.foreach(call.sendMessage)
      if !whole then call.halfClose()
      scala.concurrent.Await.result(done.future, scala.concurrent.duration.Duration(10, "s"))
    }

  private val ended =
    (Status.Code.UNAUTHENTICATED, "the leave's token ended while the request was being sent")

  private def told: Vector[Any] = applied.toArray.toVector

  test("a part sent after the leave's token is over is not handed on, and the call is refused") {
    val method       = CartStreamsGrpc.METHOD_IMPORT_ITEMS
    def item(n: Int) = AddItemRequest(quantity = n)
    assertEquals(late(new Imports, method, Some(item(1)), Some(item(2))), ended)
    assertEquals(told, Vector[Any](1))
  }

  test("an upload whose end is held back until the token is over is not applied") {
    val method = CartStreamsGrpc.METHOD_IMPORT_ITEMS
    val item   = Some(AddItemRequest(quantity = 1))
    assertEquals(late(new Whole, method, item, None), ended)
    assertEquals(told, Vector.empty[Any])
    // One that was whole in time is applied, however slowly its handler reads it.
    assertEquals(late(new Whole(slow = 5500), method, item, None, whole = true)._1, Status.Code.OK)
    assertEquals(told, Vector[Any](1))
  }

  test("a two-way call's late part is not handed on either") {
    val method = CartStreamsGrpc.METHOD_CONVERSE
    assertEquals(
      late(new Imports, method, Some(Line(sequence = 1)), Some(Line(sequence = 2))),
      ended
    )
    assertEquals(told, Vector[Any](1))
  }

  test("a method that takes one request does not run on one held back until the token is over") {
    assertEquals(
      late(new Applying, CartServiceGrpc.METHOD_ADD_ITEM, None, Some(AddItemRequest(quantity = 7))),
      ended
    )
    assertEquals(told, Vector.empty[Any])
    val watch = CartStreamsGrpc.METHOD_WATCH_CART
    assertEquals(late(new Imports, watch, None, Some(GetCartRequest())), ended)
    assertEquals(told, Vector.empty[Any])
  }
