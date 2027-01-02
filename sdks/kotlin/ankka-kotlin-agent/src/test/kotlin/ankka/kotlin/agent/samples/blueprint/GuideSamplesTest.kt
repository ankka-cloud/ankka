package ankka.kotlin.agent.samples.blueprint

import ankka.agent.javasdk.AgentClients
import ankka.agent.javasdk.Agents
import ankka.agent.javasdk.Answers
import ankka.agent.javasdk.Blueprint
import ankka.agent.javasdk.BlueprintRegistry
import ankka.agent.javasdk.RunRef
import ankka.agent.javasdk.Step
import ankka.agent.javasdk.Worker
import ankka.javasdk.Ankka
import ankka.javasdk.testkit.AnkkaTestKit
import ankka.javasdk.testkit.TestJudgmentProvider
import ankka.javasdk.testkit.TestModelProvider
import ankka.kotlin.agent.samples.planner.PreferencesEntity
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The guide's blueprint, registered and checked whole when the service starts, and run once
 * against a scripted model and a scripted judge.
 */
class GuideSamplesTest {
    private val model = TestModelProvider()

    // docs:start runtime
    private val agents = Agents.module().withModelProvider(model).withBlueprints { GuideSamples.registry }
    // docs:end runtime

    @Test
    fun `the guide's blueprint is registered when the service starts, and again is the same version`() {
        AnkkaTestKit.start(Ankka.service("brief").withModule(agents)).use { kit ->
            // docs:start register
            val blueprints = AgentClients.blueprints(kit.componentClient())
            val registered = blueprints.register(GuideSamples.brief) // Registered(name, version, isNew, notes)
            blueprints.register(GuideSamples.brief.json()) // the same, from a blueprint written as JSON
            val versions = blueprints.versions("brief") // every version, oldest first
            val current = blueprints.current("brief") // the version a run started now would use
            val first = blueprints.version("brief", 1) // one, as it was registered
            // docs:end register
            assertEquals(GuideSamples.brief.digest(), first.digest())
            assertEquals("brief", registered.name())
            assertEquals(1, registered.version())
            assertFalse(registered.isNew(), "the blueprint carried at start was registered again as new")
            assertEquals(1, versions.size)
            assertEquals(GuideSamples.brief.digest(), current.orElseThrow().digest())
        }
    }

    @Test
    fun `the guide's blueprint runs every pattern it shows`() {
        model
            .expectText("""{"points":["why","how"]}""")
            .expectCompleteTask("""{"text":"a draft about ducks"}""")
            .expectText("""{"text":"ducks, polished"}""")
            .expectText("""{"passed":true,"reasons":[]}""")
        val judge = TestJudgmentProvider().always(Answers.yesNo(GuideSamples.onTopic, 0.9))
        AnkkaTestKit.start(Ankka.service("brief").withModule(agents.withJudgments(judge))).use { kit ->
            // docs:start run
            val runs = AgentClients.runs(kit.componentClient())
            runs.start("brief", """{"topic":"ducks"}""", "brief-7")
            val run = runs.await("brief-7", Duration.ofSeconds(60))
            assertEquals("completed", run.status())
            assertEquals("""{"text":"ducks, polished"}""", run.stepNamed("polish").orElseThrow().result().orElseThrow())
            // docs:end run
        }
    }

    @Test
    fun `a tool is told the run and the step that called it`() {
        val text = GuideSamples.text
        val told =
            Blueprint.named("told")
                .input(text)
                .worker(Worker.named("teller").instructions("You tell.").tools("tell").budget(4))
                .step(Step.named("asked").ask("teller").reads("input").result(text))
        val registry = BlueprintRegistry.empty().tools(GuideSamples.tell).carrying(told)
        model.expectToolCall("tell", "{}").expectText("""{"text":"asked"}""")
        val service = Ankka.service("told").withModule(Agents.module().withModelProvider(model).withBlueprints { registry })
        AnkkaTestKit.start(service).use { kit ->
            val runs = AgentClients.runs(kit.componentClient())
            runs.start("told", """{"text":"go"}""", "told-1")
            assertEquals("completed", runs.await("told-1", Duration.ofSeconds(60)).status())
            assertEquals(listOf(RunRef("told-1", "asked", "told", 1)), GuideSamples.seen.map { it.orElseThrow() })
        }
    }

    @Test
    fun `a registry built from the context names a tool that reads an entity`() {
        val service =
            Ankka.service("brief")
                .register(PreferencesEntity::class.java)
                .withModule(Agents.module().withModelProvider(model).withBlueprints(GuideSamples::registry))
        AnkkaTestKit.start(service).use { kit ->
            assertTrue(AgentClients.blueprints(kit.componentClient()).current("brief").isPresent)
        }
    }

    @Test
    fun `the combinations and the schedule are blueprints' data`() {
        assertEquals(listOf("dig", "views"), listOf(GuideSamples.dig.name(), GuideSamples.views.name()))
        assertContains(GuideSamples.digest.json(), "Weekly")
        assertContains(GuideSamples.digest.json(), "Europe/London")
    }
}
