package ankka.javasdk.testkit.kinds

import ankka.javasdk.http.Acl
import ankka.javasdk.testkit.AnkkaTestKit
import ankka.javasdk.{Ankka, ServiceBuilder}
import ankka.testkit.LogCapturing
import io.grpc.health.v1.HealthGrpc
import io.grpc.reflection.v1.{
  ServerReflectionGrpc,
  ServerReflectionRequest,
  ServerReflectionResponse
}
import io.grpc.stub.StreamObserver
import io.grpc.{ManagedChannelBuilder, Status}

import java.util.concurrent.{CompletableFuture, TimeUnit}
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*
import scala.util.Try

/** A Java service that opts into gRPC reflection, and who it answers. */
class GrpcReflectionSuite extends munit.FunSuite with LogCapturing:

  override val munitTimeout = 2.minutes

  /** The definitions `service` lists, or the status it refuses with. */
  private def listed(service: ServiceBuilder): Either[Status.Code, Vector[String]] =
    val kit = AnkkaTestKit.start(service)
    try
      val channel = ManagedChannelBuilder.forTarget(kit.grpcAddress()).usePlaintext().build()
      try
        val answer   = CompletableFuture[ServerReflectionResponse]()
        val requests = ServerReflectionGrpc
          .newStub(channel)
          .serverReflectionInfo(new StreamObserver[ServerReflectionResponse]:
            def onNext(value: ServerReflectionResponse): Unit = answer.complete(value): Unit
            def onError(t: Throwable): Unit = answer.completeExceptionally(t): Unit
            def onCompleted(): Unit         = ())
        Try {
          requests.onNext(ServerReflectionRequest.newBuilder().setListServices("").build())
          requests.onCompleted()
        }: Unit
        answer
          .handle[Either[Status.Code, Vector[String]]]((value, failure) =>
            if failure != null then Left(Status.fromThrowable(failure).getCode)
            else Right(value.getListServicesResponse.getServiceList.asScala.map(_.getName).toVector)
          )
          .get(20, TimeUnit.SECONDS)
      finally channel.shutdownNow(): Unit
    finally kit.close()

  private def health = Ankka.service("health").withGrpcEndpoint(classOf[HealthEndpoint])

  test("a service that opts in lists its definitions, whatever their own ACL") {
    val answer = listed(health.withGrpcReflection(Acl.allowAll()))
    assert(answer.exists(_.contains(HealthGrpc.SERVICE_NAME)), answer.toString)
  }

  test("a caller reflection's ACL does not admit is told nothing") {
    val answer = listed(health.withGrpcReflection(Acl.denyAll()))
    assertEquals(answer, Left(Status.Code.PERMISSION_DENIED))
  }

  test("a service that has not opted in answers none") {
    assertEquals(listed(health), Left(Status.Code.UNIMPLEMENTED))
  }

  test("opting in states who may ask") {
    intercept[NullPointerException](health.withGrpcReflection(null))
  }
