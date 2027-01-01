package ankka.javasdk.testkit.kinds

import ankka.core.graph.GraphDelta
import ankka.javasdk.Ankka
import ankka.javasdk.testkit.AnkkaTestKit
import ankka.testkit.LogCapturing

import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*

/** A Java test puts a message on a topic its service reads, as another service would. */
class TopicKitSuite extends munit.FunSuite with LogCapturing:

  override val munitTimeout = 2.minutes

  private var kit: AnkkaTestKit = null

  override def beforeAll(): Unit =
    kit = AnkkaTestKit.start(
      Ankka
        .service("topics")
        .register(classOf[TreeNode])
        .register(classOf[Placements])
        .register(classOf[TreeGraph])
    )

  override def afterAll(): Unit = if kit != null then kit.close()

  test("a message a test publishes reaches the component that reads the topic") {
    val placed = """{"node":"by-hand","name":"placed","under":""}"""
    kit.publish(
      "placements",
      "by-hand",
      placed.getBytes(UTF_8),
      java.util.Map.of("ce-type", "placement")
    )
    kit.eventually(
      Duration.ofSeconds(30),
      () =>
        val nodes = kit.published("tree-graph").asScala.filter(_.subject.get == "by-hand")
        assert(nodes.nonEmpty, "no node yet")
        val delta = GraphDelta.serializer.fromBytes(nodes.head.text.getBytes(UTF_8))
        assertEquals(delta.properties.get("name"), Some("placed"))
    )
    val message = kit.published("placements").get(0)
    assertEquals((message.text, message.key.get), (placed, "by-hand"))
    assertEquals(message.metadata.get("ce-type"), "placement")
  }
