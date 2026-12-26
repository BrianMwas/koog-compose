package io.github.koogcompose.session

import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import io.github.koogcompose.event.KoogEvent
import io.github.koogcompose.phase.PhaseRegistry
import io.github.koogcompose.tool.PermissionLevel
import io.github.koogcompose.tool.StatefulTool
import io.github.koogcompose.tool.ToolResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** Drives the real agent graph. Only the model is scripted. */
@OptIn(ExperimentalCoroutinesApi::class)
class PhaseSessionTest {

    private fun runtimeTest(body: suspend TestScope.() -> Unit) = runTest(timeout = TURN_TIMEOUT, testBody = body)

    private fun TestScope.session(
        context: KoogComposeContext<Counter>,
        model: ScriptedModel,
        store: SessionStore = InMemorySessionStore(),
        events: RecordedEvents = RecordedEvents(),
        scope: CoroutineScope = backgroundScope,
    ) = PhaseSession(context, model, sessionId = "session", store = store, scope = scope, eventHandlers = events.handlers)

    private val onePhase: PhaseRegistry.Builder.() -> Unit = {
        phase("main", initial = true) { instructions { "Help." } }
    }

    /** Two phases that lead to each other. */
    private fun readyAndRunning(
        start: TestTool = TestTool("Start"),
        stop: TestTool = TestTool("Stop"),
    ): PhaseRegistry.Builder.() -> Unit = {
        phase("ready", initial = true) {
            instructions { "Ask what to do." }
            tool(start)
            onCondition("the user wants to go", "running")
        }
        phase("running") {
            instructions { "Keep going." }
            tool(stop)
            onCondition("the user is finished", "ready")
        }
    }

    // ── Tools ──────────────────────────────────────────────────────────────

    @Test
    fun `a phase tool runs once and the model gets its result`() = runtimeTest {
        val tool = TestTool("SendMoney")
        val model = ScriptedModel { if (it.toolResults.isEmpty()) call("SendMoney") else say("Sent.") }
        val session = session(testContext { phase("main", initial = true) { tool(tool) } }, model)

        session.turn { send("Pay Ana") }

        assertEquals("Sent.", session.lastResponse.value)
        assertEquals(1, tool.runs)
        assertEquals(listOf(emptyList(), listOf("SendMoney done")), model.requests.map { it.toolResults })
        assertEquals(mapOf("SendMoney" to 1), session.toolCallCounts.value)
    }

    @Test
    fun `global tools are offered in every phase`() = runtimeTest {
        val global = TestTool("Search")
        val model = ScriptedModel {
            when (it.index) {
                0 -> call("transition_to_running")
                1 -> call("Search")
                else -> say("Found it.")
            }
        }
        val session = session(testContext(globalTools = listOf(global), phases = readyAndRunning()), model)

        session.turn { send("Go and search") }

        assertEquals(setOf("Search", "Start", "transition_to_running"), model.requests[0].tools.toSet())
        assertEquals(setOf("Search", "Stop", "transition_to_ready"), model.requests[1].tools.toSet())
        assertEquals(1, global.runs)
        assertEquals("Found it.", session.lastResponse.value)
    }

    @Test
    fun `a reply with both text and a tool call still runs the tool`() = runtimeTest {
        val tool = TestTool("Search")
        val model = ScriptedModel {
            if (it.toolResults.isEmpty()) say("Let me check.") + call("Search") else say("Here it is.")
        }
        val session = session(testContext { phase("main", initial = true) { tool(tool) } }, model)

        session.turn { send("Find it") }

        assertEquals(1, tool.runs)
        assertEquals("Here it is.", session.lastResponse.value)
    }

    @Test
    fun `the default step limit leaves room for a job with several tools`() = runtimeTest {
        val tool = TestTool("Stop")
        val model = ScriptedModel {
            when (it.index) {
                0 -> call("transition_to_running")
                in 1..8 -> call("Stop")
                else -> say("All done.")
            }
        }
        val session = session(testContext(phases = readyAndRunning(stop = tool)), model)

        session.turn { send("Do it all") }

        assertNull(session.error.value)
        assertEquals(8, tool.runs)
        assertEquals("All done.", session.lastResponse.value)
    }

    @Test
    fun `a tool that throws reports a failure and the turn goes on`() = runtimeTest {
        val events = RecordedEvents()
        val tool = TestTool("Flaky") { error("no signal") }
        val model = ScriptedModel { if (it.toolResults.isEmpty()) call("Flaky") else say("That didn't work.") }
        val session = session(testContext { phase("main", initial = true) { tool(tool) } }, model, events = events)

        session.turn { send("Try") }

        assertEquals("That didn't work.", session.lastResponse.value)
        assertTrue("no signal" in model.requests.last().toolResults.single())
        assertIs<ToolResult.Failure>(events.of<KoogEvent.ToolExecutionCompleted>().single().result)
    }

    @Test
    fun `a rate limit holds across turns and shows up as denied`() = runtimeTest {
        val events = RecordedEvents()
        val tool = TestTool("Sms")
        val model = ScriptedModel { if (it.toolResults.isEmpty()) call("Sms") else say("ok") }
        val context = testContext(config = { guardrails { rateLimit("Sms", max = 1, per = 10.minutes) } }) {
            phase("main", initial = true) { tool(tool) }
        }
        val session = session(context, model, events = events)

        session.turn { send("Text Ana") }
        session.turn { send("Text her again") }

        assertEquals(1, tool.runs)
        val results = events.of<KoogEvent.ToolExecutionCompleted>().map { it.result }
        assertEquals(ToolResult.Success("Sms done"), results[0])
        assertIs<ToolResult.Denied>(results[1])
    }

    // ── Phases ─────────────────────────────────────────────────────────────

    @Test
    fun `a transition continues the turn in the next phase and later turns stay there`() = runtimeTest {
        val events = RecordedEvents()
        val model = ScriptedModel { if (it.index == 0) call("transition_to_running") else say("On it.") }
        val session = session(testContext(phases = readyAndRunning()), model, events = events)

        session.turn { send("Go") }
        assertEquals("running", session.currentPhase.value)

        session.turn { send("Still there?") }

        assertEquals(listOf("ready", "running", "running"), model.requests.map { it.phase })
        assertTrue("Keep going." in model.requests.last().instructions)
        assertTrue("Ask what to do." !in model.requests.last().instructions)
        assertEquals(listOf("Go", "Still there?"), model.requests.last().userTexts)
        val transition = events.of<KoogEvent.PhaseTransitioned>().single()
        assertEquals("ready" to "running", transition.fromPhaseName to transition.toPhaseName)
    }

    @Test
    fun `a transition can lead back to the first phase`() = runtimeTest {
        val model = ScriptedModel {
            when (it.index) {
                0 -> call("transition_to_running")
                1 -> call("transition_to_ready")
                else -> say("Back.")
            }
        }
        val session = session(testContext(phases = readyAndRunning()), model)

        session.turn { send("There and back") }

        assertEquals(listOf("ready", "running", "ready"), model.requests.map { it.phase })
        assertEquals("ready", session.currentPhase.value)
        assertEquals("Back.", session.lastResponse.value)
    }

    @Test
    fun `a transition that a guardrail denies does not happen`() = runtimeTest {
        val model = ScriptedModel {
            when (it.index) {
                0, 2 -> call("transition_to_ready")
                1 -> say("Stopped.")
                else -> say("Can't right now.")
            }
        }
        val context = testContext(
            config = { guardrails { rateLimit("transition_to_ready", max = 1, per = 10.minutes) } },
            phases = readyAndRunning(),
        )
        val session = session(context, model)
        session.forceTransitionTo("running")
        session.turn { send("Stop") }
        assertEquals("ready", session.currentPhase.value)
        session.forceTransitionTo("running")

        session.turn { send("Stop") }

        assertEquals("running", session.currentPhase.value)
        assertEquals("Can't right now.", session.lastResponse.value)
    }

    @Test
    fun `subphases run in order and only the last one can leave the phase`() = runtimeTest {
        val model = ScriptedModel { say("reply ${it.index}") }
        val context = testContext {
            phase("trip", initial = true) {
                instructions { "Plan a trip." }
                subphase("flights") { instructions { "Find flights." }; tool(TestTool("Flights")) }
                subphase("hotels") { instructions { "Find hotels." }; tool(TestTool("Hotels")) }
                onCondition("done", "end")
            }
            phase("end") { instructions { "Wrap up." } }
        }
        val session = session(context, model)

        session.turn { send("Lisbon") }

        assertEquals(listOf(listOf("Flights"), listOf("Hotels", "transition_to_end")), model.requests.map { it.tools })
        assertTrue(model.requests.all { "Plan a trip." in it.instructions })
        assertEquals("reply 1", session.lastResponse.value)
    }

    @Test
    fun `resumeAt runs in the given phase without inventing a user message`() = runtimeTest {
        val store = InMemorySessionStore()
        val events = RecordedEvents()
        val model = ScriptedModel { say("Time to stretch!") }
        val session = session(testContext(phases = readyAndRunning()), model, store, events)

        session.turn { resumeAt("running", sessionId, null) }

        assertEquals("running", model.requests.single().phase)
        assertEquals("running", session.currentPhase.value)
        assertEquals("", events.of<KoogEvent.TurnStarted>().single().text)
        val history = store.load("session")!!.messageHistory
        assertEquals(emptyList(), history.filter { it.role == "user" })

        session.turn { send("Thanks") }

        val conversation = model.requests.last().prompt.messages.filter { it !is Message.System }
        assertIs<Message.User>(conversation.first(), "Models reject a conversation that the assistant starts")
        assertEquals("Thanks", conversation.last().textContent())
    }

    @Test
    fun `resumeAt rejects an unknown phase`() = runtimeTest {
        val session = session(testContext(phases = readyAndRunning()), ScriptedModel { say("ok") })

        assertFailsWith<IllegalArgumentException> { session.resumeAt("nope", "session", null) }
        assertEquals(0, session.turnId.value)
    }

    // ── Failures ───────────────────────────────────────────────────────────

    @Test
    fun `a failed model call is retried without repeating the tools before it`() = runtimeTest {
        val tool = TestTool("SendMoney")
        val model = ScriptedModel {
            when (it.index) {
                0 -> call("SendMoney")
                1, 2 -> error("overloaded")
                else -> say("Sent.")
            }
        }
        val session = session(testContext { phase("main", initial = true) { tool(tool) } }, model)

        session.turn { send("Pay Ana") }

        assertEquals("Sent.", session.lastResponse.value)
        assertEquals(1, tool.runs)
        assertEquals(4, model.requests.size)
    }

    @Test
    fun `a turn that fails for good reports it once and the next turn works`() = runtimeTest {
        val events = RecordedEvents()
        var isDown = true
        val model = ScriptedModel { if (isDown) error("offline") else say("Hi!") }
        val session = session(testContext(phases = onePhase), model, events = events)

        session.turn { send("Hello") }

        assertIs<AgentActivity.Failed>(session.activity.value)
        assertEquals(false, session.isRunning.value)
        assertEquals(3, model.requests.size)
        assertEquals(1, events.of<KoogEvent.TurnFailed>().size)

        isDown = false
        session.turn { send("Hello") }

        assertEquals("Hi!", session.lastResponse.value)
        assertNull(session.error.value)
        assertEquals(1, events.of<KoogEvent.TurnCompleted>().size)
    }

    @Test
    fun `after a failed turn the model still knows what its tools did`() = runtimeTest {
        val tool = TestTool("SendMoney")
        val model = ScriptedModel {
            when (it.index) {
                0 -> call("SendMoney")
                1, 2, 3 -> error("offline")
                else -> say("It was already sent.")
            }
        }
        val session = session(testContext { phase("main", initial = true) { tool(tool) } }, model)
        session.turn { send("Pay Ana") }
        assertIs<AgentActivity.Failed>(session.activity.value)

        session.turn { send("Did it work?") }

        val lastPrompt = model.requests.last().prompt.messages
        assertEquals(listOf("Pay Ana", "Did it work?"), model.requests.last().userTexts)
        assertTrue(lastPrompt.any { message -> message.parts.any { it is MessagePart.Tool.Result && it.output == "SendMoney done" } })
        assertEquals(1, tool.runs)
    }

    @Test
    fun `sending the same message over and over is reported as stuck`() = runtimeTest {
        val events = RecordedEvents()
        val model = ScriptedModel { say("?") }
        val context = testContext(
            config = { stuckDetection { threshold = 3; fallbackMessage = "Try something else." } },
            phases = onePhase,
        )
        val session = session(context, model, events = events)

        repeat(3) { session.turn { send("again") } }

        assertEquals(AgentActivity.Blocked, session.activity.value)
        assertEquals("Try something else.", session.lastResponse.value)
        assertEquals(2, model.requests.size)
        assertEquals(1, events.of<KoogEvent.AgentStuck>().size)
    }

    // ── Streaming ──────────────────────────────────────────────────────────

    @Test
    fun `tokens arrive in order and replies within a turn are kept apart`() = runtimeTest {
        val model = ScriptedModel {
            if (it.toolResults.isEmpty()) say("Let me check that for you.") + call("Search") else say("It opens at nine.")
        }
        val session = session(testContext { phase("main", initial = true) { tool(TestTool("Search")) } }, model)
        val expected = "Let me check that for you.\n\nIt opens at nine."
        val shown = async(UnconfinedTestDispatcher(testScheduler)) {
            session.responseStream.scan("", String::plus).first { it.length >= expected.length }
        }

        session.turn { send("When does it open?") }

        assertEquals(expected, shown.await())
    }

    @Test
    fun `without streaming the reply still reaches the response stream`() = runtimeTest {
        val model = ScriptedModel { say("Hello there") }
        val session = session(testContext(config = { streamingEnabled = false }, phases = onePhase), model)
        val tokens = async(UnconfinedTestDispatcher(testScheduler)) { session.responseStream.take(1).toList() }

        session.turn { send("Hi") }

        assertContentEquals(listOf("Hello there"), tokens.await())
    }

    // ── Approvals ──────────────────────────────────────────────────────────

    @Test
    fun `tools that ask at the same time are approved one after the other`() = runtimeTest {
        val events = RecordedEvents()
        val pay = TestTool("Pay", PermissionLevel.SENSITIVE)
        val delete = TestTool("Delete", PermissionLevel.SENSITIVE)
        val model = ScriptedModel { if (it.toolResults.isEmpty()) call("Pay", "Delete") else say("Done.") }
        val context = testContext {
            phase("main", initial = true) {
                parallel {
                    branch("pay") { tool(pay) }
                    branch("delete") { tool(delete) }
                }
            }
        }
        val session = session(context, model, events = events)
        session.send("Pay and clean up")

        repeat(2) {
            val pending = session.awaitConfirmation()
            session.activity.first { it is AgentActivity.WaitingForInput }
            if (pending.tool.name == "Pay") {
                session.permissionManager.onUserConfirmed(pending)
            } else {
                session.permissionManager.onUserDenied(pending)
            }
        }
        session.awaitTurn(1)

        assertEquals("Done.", session.lastResponse.value)
        assertEquals(1, pay.runs)
        assertEquals(0, delete.runs)
        assertEquals(2, events.of<KoogEvent.ToolConfirmationRequested>().size)
        assertEquals(2, session.auditLogger.replayedEntries.size)
    }

    @Test
    fun `sensitive tools run without asking when the config says so`() = runtimeTest {
        val pay = TestTool("Pay", PermissionLevel.SENSITIVE)
        val model = ScriptedModel { if (it.toolResults.isEmpty()) call("Pay") else say("Paid.") }
        val context = testContext(config = { requireConfirmationForSensitive = false }) {
            phase("main", initial = true) { tool(pay) }
        }
        val session = session(context, model)

        session.turn { send("Pay") }

        assertEquals(1, pay.runs)
    }

    @Test
    fun `cancelling withdraws the approval and the messages behind it`() = runtimeTest {
        val events = RecordedEvents()
        val pay = TestTool("Pay", PermissionLevel.SENSITIVE)
        val model = ScriptedModel { if (it.index == 0) call("Pay") else say("Okay, I didn't pay.") }
        val session = session(testContext { phase("main", initial = true) { tool(pay) } }, model, events = events)
        session.send("Pay")
        session.send("And tell Ana")
        val pending = session.awaitConfirmation()

        session.cancel()
        session.activity.first { it == AgentActivity.Idle }

        assertNull(session.permissionManager.pendingConfirmation.value)
        assertIs<ToolResult.Denied>(session.permissionManager.onUserConfirmed(pending))
        assertEquals(0, pay.runs)
        assertEquals(1, model.requests.size)
        assertEquals(0, events.of<KoogEvent.TurnFailed>().size)

        session.turn { send("What happened?") }

        assertEquals("Okay, I didn't pay.", session.lastResponse.value)
        assertEquals(listOf("Pay", "What happened?"), model.requests.last().userTexts)
    }

    // ── Turn order ─────────────────────────────────────────────────────────

    @Test
    fun `messages sent while a turn is running wait for it`() = runtimeTest {
        val firstReply = CompletableDeferred<Unit>()
        val model = ScriptedModel {
            if (it.index == 0) firstReply.await()
            say("reply ${it.index}")
        }
        val session = session(testContext(phases = onePhase), model)

        session.send("one")
        session.send("two")
        session.send("three")
        session.turnId.first { it == 1 }
        firstReply.complete(Unit)
        session.awaitTurn(3)

        assertEquals(listOf("one", "two", "three"), model.requests.last().userTexts)
        assertEquals("reply 2", session.lastResponse.value)
    }

    @Test
    fun `reset stops the running turn and forgets the conversation`() = runtimeTest {
        val store = InMemorySessionStore()
        val model = ScriptedModel { if (it.index == 0) CompletableDeferred<Unit>().await(); say("Fresh start") }
        val session = session(testContext(phases = readyAndRunning()), model, store)
        session.forceTransitionTo("running")
        session.send("This will hang")
        session.turnId.first { it == 1 }

        session.reset()
        session.activity.first { it == AgentActivity.Idle }

        assertEquals("ready", session.currentPhase.value)
        assertEquals(0, session.turnId.value)
        assertNull(store.load("session"))

        session.turn { send("Hello") }

        assertEquals(listOf("Hello"), model.requests.last().userTexts)
    }

    // ── Shared state ───────────────────────────────────────────────────────

    private class CountTool(override val stateStore: KoogStateStore<Counter>) : StatefulTool<Counter>() {
        override val name = "Count"
        override val description = "Counts"
        override val permissionLevel = PermissionLevel.SAFE
        override suspend fun executeInternal(args: JsonObject): ToolResult {
            stateStore.update { it.copy(count = it.count + 1) }
            return ToolResult.Success("counted")
        }
    }

    private fun countOnce() = ScriptedModel { if (it.toolResults.isEmpty()) call("Count") else say("Counted.") }

    @Test
    fun `tools can use the state of the definition they are declared in`() = runtimeTest {
        val definition = koogCompose<Counter> {
            provider { ollama(model = "test") }
            initialState { Counter(count = 10) }
            phases {
                phase("main", initial = true) { tool(CountTool(stateStore)) }
            }
        }
        val session = definition.createPhaseSession(countOnce(), backgroundScope)

        session.turn { send("Count") }

        assertEquals(11, session.appState!!.value.count)
    }

    @Test
    fun `a session can share a state store with the rest of the app`() = runtimeTest {
        // Named like the builder's own property, which must not take precedence over it.
        val stateStore = KoogStateStore(Counter(count = 10))
        val definition = koogCompose<Counter> {
            provider { ollama(model = "test") }
            initialState(stateStore)
            phases { phase("main", initial = true) { tool(CountTool(stateStore)) } }
        }
        val session = definition.createPhaseSession(countOnce(), backgroundScope)

        session.turn { send("Count") }

        assertEquals(11, session.appState!!.value.count)
        assertEquals(11, stateStore.current.count)
    }

    @Test
    fun `instructions show the state at the moment the phase is entered`() = runtimeTest {
        val stateStore = KoogStateStore(Counter())
        val context = testContext(state = { initialState(stateStore) }) {
            phase("count", initial = true) {
                instructions { "Counted ${stateStore.current.count} so far. Use [Count]." }
                tool(CountTool(stateStore))
                onCondition("counted", "report")
            }
            phase("report") { instructions { "Report the count of ${stateStore.current.count}." } }
        }
        val model = ScriptedModel {
            when (it.index) {
                0 -> call("Count")
                1 -> call("transition_to_report")
                else -> say("Done.")
            }
        }
        val session = session(context, model)

        session.turn { send("Count once") }

        assertTrue("Counted 0 so far." in model.requests.first().instructions)
        assertTrue("[SAFE]" in model.requests.first().instructions, "The tool reference should be expanded")
        assertTrue("Report the count of 1." in model.requests.last().instructions)
    }

    @Test
    fun `brackets in app data are not mistaken for a tool`() = runtimeTest {
        var note = "nothing"
        val model = ScriptedModel { say("Noted.") }
        val session = session(testContext { phase("main", initial = true) { instructions { "Note: $note" } } }, model)
        note = "[Urgent] call Ana"

        session.turn { send("What's my note?") }

        assertEquals("Noted.", session.lastResponse.value)
        assertTrue("Note: [Urgent] call Ana" in model.requests.single().instructions)
    }

    @Test
    fun `using the state before it is set explains what is missing`() {
        val error = assertFailsWith<IllegalStateException> {
            koogCompose<Counter> {
                provider { ollama(model = "test") }
                phases { phase("main", initial = true) { tool(CountTool(stateStore)) } }
            }
        }
        assertTrue("initial state" in error.message!!)
    }

    // ── Persistence ────────────────────────────────────────────────────────

    @Test
    fun `a new session continues where the last one stopped`() = runtimeTest {
        val store = InMemorySessionStore()
        lateinit var context: KoogComposeContext<Counter>
        val start = TestTool("Start") { context.stateStore!!.update { it.copy(count = it.count + 1) } }
        context = testContext(phases = readyAndRunning(start))
        val firstModel = ScriptedModel {
            when (it.index) {
                0 -> call("Start")
                1 -> call("transition_to_running")
                else -> say("Started.")
            }
        }
        session(context, firstModel, store).turn { send("Start") }

        val model = ScriptedModel { say("Welcome back.") }
        val restarted = session(testContext(phases = readyAndRunning()), model, store)

        // Before anything is sent, so that the first screen is already right.
        assertEquals("running", restarted.currentPhase.first { it == "running" })
        assertEquals(1, restarted.appState!!.value.count)
        assertEquals(mapOf("Start" to 1, "transition_to_running" to 1), restarted.toolCallCounts.value)

        restarted.turn { send("I'm back") }

        assertEquals("running", model.requests.single().phase)
        assertEquals(listOf("Start", "I'm back"), model.requests.single().userTexts)
    }

    @Test
    fun `parallel tool calls keep their shape in the saved history`() = runtimeTest {
        val store = InMemorySessionStore()
        val phases: PhaseRegistry.Builder.() -> Unit = {
            phase("main", initial = true) { tool(TestTool("A")); tool(TestTool("B")) }
        }
        val first = ScriptedModel { if (it.toolResults.isEmpty()) say("Both then.") + call("A", "B") else say("Done.") }
        session(testContext(phases = phases), first, store).turn { send("Do both") }

        val model = ScriptedModel { say("ok") }
        session(testContext(phases = phases), model, store).turn { send("Next") }

        val messages = model.requests.single().prompt.messages.filter { it !is Message.System }
        assertEquals(
            listOf(
                "User: Text",
                "Assistant: Text Call Call",
                "User: Result Result",
                "Assistant: Text",
                "User: Text",
            ),
            messages.map { message -> message::class.simpleName + ": " + message.parts.joinToString(" ") { it::class.simpleName!! } }
        )
    }

    @Test
    fun `state saved by an older version is migrated`() = runtimeTest {
        val store = InMemorySessionStore()
        store.save("session", savedSession(state = """{"clicks":7}""", version = 1))
        val migration = object : StateMigration<Counter> {
            override val schemaVersion = 2
            override suspend fun migrate(json: JsonObject, fromVersion: Int) =
                JsonObject(mapOf("count" to json.getValue("clicks")))
            override fun decodeMigrated(json: JsonObject) = Json.decodeFromJsonElement(Counter.serializer(), json)
        }
        val context = testContext(
            state = { initialState(Counter.serializer(), migration) { Counter() } },
            phases = onePhase,
        )
        val session = session(context, ScriptedModel { say("ok") }, store)

        assertEquals(7, session.appState!!.first { it.count != 0 }.count)
        session.turn { send("Hi") }

        val saved = store.load("session")!!
        assertEquals("""{"count":7}""" to 2, saved.serializedState to saved.serializedStateVersion)
    }

    @Test
    fun `state that can't be read fails the turn and is left alone`() = runtimeTest {
        val store = InMemorySessionStore()
        store.save("session", savedSession(state = "not json", version = 1))
        val model = ScriptedModel { say("ok") }
        val session = session(testContext(phases = onePhase), model, store)

        session.turn { send("Hi") }

        assertIs<AgentActivity.Failed>(session.activity.value)
        assertEquals("not json", store.load("session")!!.serializedState)
        assertEquals(0, model.requests.size)
    }

    @Test
    fun `a saved phase that no longer exists falls back to the first one`() = runtimeTest {
        val store = InMemorySessionStore()
        store.save("session", savedSession(phase = "removed"))
        val session = session(testContext(phases = readyAndRunning()), ScriptedModel { say("ok") }, store)

        session.turn { send("Hi") }

        assertEquals("ok", session.lastResponse.value)
        assertEquals("ready", session.currentPhase.value)
    }

    @Test
    fun `closing the screen during a turn still saves what its tools did`() = runtimeTest {
        val store = InMemorySessionStore()
        lateinit var context: KoogComposeContext<Counter>
        val start = TestTool("Start") { context.stateStore!!.update { it.copy(count = 5) } }
        context = testContext(phases = readyAndRunning(start))
        val isWaiting = CompletableDeferred<Unit>()
        val model = ScriptedModel {
            if (it.index == 0) return@ScriptedModel call("Start")
            isWaiting.complete(Unit)
            CompletableDeferred<Unit>().await()
            emptyList()
        }
        val screen = CoroutineScope(Job())
        session(context, model, store, scope = screen).send("Start")
        isWaiting.await()

        screen.coroutineContext.job.cancelAndJoin()

        assertEquals("""{"count":5}""", store.load("session")!!.serializedState)
    }

    @Test
    fun `the event stream has every turn from start to end`() = runtimeTest {
        val model = ScriptedModel { if (it.index == 1) error("offline") else say("ok") }
        val session = session(testContext(config = { retry { maxAttempts = 1 } }, phases = onePhase), model)
        val turns = async(UnconfinedTestDispatcher(testScheduler)) {
            session.events
                .filter { it is KoogEvent.TurnStarted || it is KoogEvent.TurnCompleted || it is KoogEvent.TurnFailed }
                .map { it::class.simpleName + " " + it.turnId }
                .take(6).toList()
        }

        session.send("one")
        session.send("two")
        session.send("three")

        assertEquals(
            listOf("TurnStarted 1", "TurnCompleted 1", "TurnStarted 2", "TurnFailed 2", "TurnStarted 3", "TurnCompleted 3"),
            turns.await(),
        )
    }

    @Test
    fun `an event handler passed both ways is called once`() = runtimeTest {
        val events = RecordedEvents()
        val context = testContext(phases = onePhase).copy(eventHandlers = events.handlers)
        val session = session(context, ScriptedModel { say("ok") }, events = events)

        session.turn { send("Hi") }

        assertEquals(1, events.of<KoogEvent.TurnStarted>().size)
    }

    private fun savedSession(
        phase: String = "main",
        state: String? = null,
        version: Int = 1,
    ) = AgentSession(
        sessionId = "session",
        currentPhaseName = phase,
        messageHistory = emptyList(),
        serializedState = state,
        serializedStateVersion = version,
        createdAt = 0,
        updatedAt = 0,
    )
}
