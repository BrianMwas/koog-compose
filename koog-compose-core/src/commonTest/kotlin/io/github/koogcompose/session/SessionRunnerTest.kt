package io.github.koogcompose.session

import io.github.koogcompose.event.KoogEvent
import io.github.koogcompose.tool.HandoffBuilder
import io.github.koogcompose.tool.HandoffTool
import io.github.koogcompose.tool.PermissionLevel
import io.github.koogcompose.tool.handoff
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** Drives the real agent graph. Only the model is scripted. */
class SessionRunnerTest {

    private fun runtimeTest(body: suspend TestScope.() -> Unit) = runTest(timeout = TURN_TIMEOUT, testBody = body)

    private val pay = TestTool("Pay", PermissionLevel.SENSITIVE)
    private val billing = koogAgent("billing") {
        instructions { "You handle money." }
        phases {
            phase("invoices", initial = true) {
                instructions { "Handle invoices." }
                tool(pay)
            }
            phase("reminders") { instructions { "Remind about payments." } }
        }
    }

    private fun TestScope.runner(
        model: ScriptedModel,
        store: SessionStore = InMemorySessionStore(),
        events: RecordedEvents = RecordedEvents(),
        specialist: KoogAgentDefinition = billing,
        config: KoogSessionConfig.Builder.() -> Unit = {},
        handoff: HandoffBuilder.() -> Unit = {},
    ): SessionRunner<Counter> {
        val definition = koogCompose<Counter> {
            provider { ollama(model = "test") }
            initialState(Counter.serializer()) { Counter() }
            store { store }
            main {
                instructions { "You greet people." }
                phases {
                    phase("reception", initial = true) {
                        instructions { "Find out what they need." }
                        tool(handoff(specialist, handoff))
                    }
                }
            }
            agents(specialist)
            sessionConfig {
                retry { initialDelayMs = 1 }
                config()
            }
        }
        @Suppress("UNCHECKED_CAST")
        val session = (definition as KoogSession<Counter>).copy(eventHandlers = events.handlers)
        return SessionRunner(session, "session", backgroundScope, testExecutor = model)
    }

    /** Hands off at reception, and otherwise replies. */
    private fun handoffModel() = ScriptedModel {
        if (it.phase == "reception") call("handoff_to_billing") else say("Billing here.")
    }

    @Test
    fun `the specialist answers after a handoff and stays active`() = runtimeTest {
        val events = RecordedEvents()
        val model = handoffModel()
        val runner = runner(model, events = events)

        runner.turn { send("My invoice is wrong") }
        assertEquals("Billing here.", runner.lastResponse.value)
        assertEquals("billing", runner.activeAgentName.value)
        assertEquals("invoices", runner.currentPhase.value)
        assertEquals(listOf("reception", "invoices"), model.requests.map { it.phase })

        runner.turn { send("Can you fix it?") }

        assertEquals("invoices", model.requests.last().phase)
        assertEquals(listOf("My invoice is wrong", "Can you fix it?"), model.requests.last().userTexts)
        assertEquals(2, events.of<KoogEvent.TurnStarted>().size)
        assertEquals(2, events.of<KoogEvent.TurnCompleted>().size)
    }

    @Test
    fun `an agent sees its own instructions and those of its phase`() = runtimeTest {
        val model = handoffModel()

        runner(model).turn { send("Hi") }

        val (reception, invoices) = model.requests.first() to model.requests.last()
        assertTrue("You greet people." in reception.instructions && "Find out what they need." in reception.instructions)
        assertTrue("You handle money." in invoices.instructions && "Handle invoices." in invoices.instructions)
        assertTrue("You greet people." !in invoices.instructions)
    }

    @Test
    fun `a specialist without the history only knows its own conversation`() = runtimeTest {
        val store = InMemorySessionStore()
        val model = ScriptedModel {
            when {
                it.phase == "invoices" -> say("Billing here.")
                it.userTexts.last() == "Secret" -> say("Noted.")
                else -> call("handoff_to_billing")
            }
        }
        val runner = runner(model, store) { continueHistory = false }

        runner.turn { send("Secret") }
        runner.turn { send("Invoice please") }
        runner.turn { send("Thanks") }
        assertEquals(listOf("Invoice please", "Thanks"), model.requests.last().userTexts)

        val restarted = runner(model, store) { continueHistory = false }
        restarted.turn { send("Me again") }

        assertEquals(listOf("Invoice please", "Thanks", "Me again"), model.requests.last().userTexts)
        assertEquals("billing", restarted.activeAgentName.value)
    }

    @Test
    fun `a specialist can hand back to the main agent and its conversation`() = runtimeTest {
        val handBack = koogAgent("billing") {
            phases {
                phase("invoices", initial = true) { tool(HandoffTool("main", "Anything but money")) }
            }
        }
        val model = ScriptedModel {
            when (it.index) {
                0 -> say("Hello Ana.")
                1 -> call("handoff_to_billing")
                2 -> say("Paid.")
                3 -> call("handoff_to_main")
                else -> say("Bye Ana.")
            }
        }
        val runner = runner(model, specialist = handBack) { continueHistory = false }
        runner.turn { send("I'm Ana") }
        runner.turn { send("Pay") }

        runner.turn { send("Bye") }

        assertEquals("Bye Ana.", runner.lastResponse.value)
        assertEquals("main", runner.activeAgentName.value)
        assertEquals("reception", model.requests.last().phase)
        assertEquals(listOf("I'm Ana", "Pay", "Bye"), model.requests.last().userTexts)
    }

    @Test
    fun `agents that keep handing off to each other fail the turn`() = runtimeTest {
        val handBack = koogAgent("billing") {
            phases {
                phase("invoices", initial = true) { tool(HandoffTool("main", "Anything but money")) }
            }
        }
        val model = ScriptedModel {
            if (it.phase == "reception") call("handoff_to_billing") else call("handoff_to_main")
        }
        val runner = runner(model, specialist = handBack)

        runner.turn { send("Hi") }

        assertIs<AgentActivity.Failed>(runner.activity.value)
        assertEquals(15, model.requests.size)
    }

    @Test
    fun `a handoff that a guardrail denies does not happen`() = runtimeTest {
        val model = ScriptedModel {
            when {
                it.phase == "invoices" -> say("Billing here.")
                it.toolResults.isEmpty() -> call("handoff_to_billing")
                else -> say("Nobody is available.")
            }
        }
        val runner = runner(model, config = {
            guardrails { rateLimit("handoff_to_billing", max = 1, per = 10.minutes) }
        })
        runner.turn { send("Invoice") }
        runner.reset()
        runner.activity.first { it == AgentActivity.Idle }
        assertEquals("main", runner.activeAgentName.value)

        runner.turn { send("Invoice") }

        assertEquals("Nobody is available.", runner.lastResponse.value)
        assertEquals("main", runner.activeAgentName.value)
    }

    @Test
    fun `a sensitive tool waits for approval`() = runtimeTest {
        val model = ScriptedModel {
            when {
                it.phase == "reception" -> call("handoff_to_billing")
                it.toolResults.any { result -> result.startsWith("Pay") } -> say("Paid.")
                else -> call("Pay")
            }
        }
        val runner = runner(model)
        runner.send("Pay my invoice")

        val pending = runner.awaitConfirmation()
        assertEquals("Pay", pending.tool.name)
        assertEquals(0, pay.runs)
        runner.permissionManager.onUserConfirmed(pending)
        runner.activity.first { it is AgentActivity.Completed }

        assertEquals("Paid.", runner.lastResponse.value)
        assertEquals(1, pay.runs)
    }

    @Test
    fun `resumeAt switches to the agent that owns the phase`() = runtimeTest {
        val model = ScriptedModel { say("Your invoice is due.") }
        val runner = runner(model)

        runner.turn { resumeAt("reminders", "", null) }

        assertEquals("reminders", model.requests.single().phase)
        assertEquals("billing", runner.activeAgentName.value)
    }

    @Test
    fun `resumeAt with an unknown phase fails the turn`() = runtimeTest {
        val runner = runner(handoffModel())

        runner.turn { resumeAt("nope", "", null) }

        assertIs<UnknownPhaseException>(runner.error.value)
        assertEquals("main", runner.activeAgentName.value)
    }

    @Test
    fun `a new runner continues with the agent that was active`() = runtimeTest {
        val store = InMemorySessionStore()
        runner(handoffModel(), store).turn { send("Invoice") }

        val model = handoffModel()
        val restarted = runner(model, store)
        restarted.activeAgentName.first { it == "billing" }
        restarted.turn { send("Hello again") }

        assertEquals("invoices", model.requests.single().phase)
        assertEquals(listOf("Invoice", "Hello again"), model.requests.single().userTexts)
    }

    @Test
    fun `reset goes back to the main agent and forgets every conversation`() = runtimeTest {
        val store = InMemorySessionStore()
        val runner = runner(handoffModel(), store) { continueHistory = false }
        runner.turn { send("Invoice") }

        runner.reset()
        runner.activity.first { it == AgentActivity.Idle }

        assertEquals("main", runner.activeAgentName.value)
        assertEquals("reception", runner.currentPhase.value)
        assertEquals(0, store.size)
    }
}
