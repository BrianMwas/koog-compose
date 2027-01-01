package io.github.koogcompose.session

import io.github.koogcompose.event.KoogEvent
import io.github.koogcompose.phase.PhaseRegistry
import io.github.koogcompose.tool.HandoffTool
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the user sees of a conversation, and what they can do with its last turn. Only the model is scripted. */
class ConversationTest {

    private fun runtimeTest(body: suspend TestScope.() -> Unit) = runTest(timeout = TURN_TIMEOUT, testBody = body)

    private val store = InMemorySessionStore()
    private val events = RecordedEvents()

    private fun TestScope.session(
        model: ScriptedModel,
        scope: CoroutineScope = backgroundScope,
        config: KoogConfig.Builder.() -> Unit = {},
        phases: PhaseRegistry.Builder.() -> Unit = { phase("main", initial = true) { tool(TestTool("Search")) } },
    ) = PhaseSession(
        context = testContext(config = { retry { maxAttempts = 1 }; config() }, phases = phases),
        executor = model,
        sessionId = "session",
        store = store,
        scope = scope,
        eventHandlers = events.handlers,
    )

    /** Records every call of `onFinish`. */
    private class Finishes(session: KoogSessionHandle) {
        private val calls = MutableStateFlow<List<Pair<FinishReason, ChatMessage?>>>(emptyList())
        val reasons get() = calls.value.map { it.first }
        val messages get() = calls.value.map { it.second }

        init {
            session.onFinish = { reason, message -> calls.update { it + (reason to message) } }
        }

        suspend fun await(count: Int) = calls.first { it.size >= count }
    }

    private fun ChatMessage.describe() = "$role $state: " + parts.joinToString { part ->
        when (part) {
            is MessagePart.Text -> part.text
            is MessagePart.Reasoning -> "(${part.text})"
            is MessagePart.ToolCall -> "${part.toolName}?"
            is MessagePart.ToolResult -> part.result
            else -> part.toString()
        }
    }

    private val KoogSessionHandle.conversation get() = messages.value.map { it.describe() }

    /** Says [text] and then keeps the turn open until it's cancelled. */
    private fun hangingModel(vararg before: Pair<Int, suspend () -> Unit> = emptyArray()) = ScriptedModel {
        before.toMap()[it.index]?.invoke()
        awaitCancellation()
    }

    // ── Messages ───────────────────────────────────────────────────────────

    private val thoughtfulModel = ScriptedModel {
        if (it.toolResults.isEmpty()) think("Better look.") + say("Let me check.") + call("Search")
        else think("Got it.") + say("It's sunny.")
    }
    private val thoughtfulReply =
        "ASSISTANT COMPLETE: (Better look.), Let me check., Search?, Search done, (Got it.), It's sunny."

    @Test
    fun `a reply holds everything that happened in its turn in order`() = runtimeTest {
        val session = session(thoughtfulModel)

        session.turn { send("Weather?") }

        assertEquals(listOf("USER COMPLETE: Weather?", thoughtfulReply), session.conversation)
        val reply = session.messages.value.last()
        assertEquals("Let me check.\n\nIt's sunny.", reply.textContent)
        assertEquals(listOf("Search"), reply.toolCallsUsed)
        val (call, result) = reply.parts.filterIsInstance<MessagePart.ToolCall>().single() to
            reply.parts.filterIsInstance<MessagePart.ToolResult>().single()
        assertEquals(call.id, result.id)
        with(assertNotNull(reply.metadata)) {
            assertEquals("test", model)
            assertEquals(200, inputTokens)
            assertEquals(20, outputTokens)
            assertEquals(FinishReason.STOP, finishReason)
            assertTrue(assertNotNull(latencyMs) >= 0)
        }
    }

    @Test
    fun `a reply is the same without streaming`() = runtimeTest {
        val session = session(thoughtfulModel, config = { streamingEnabled = false })

        session.turn { send("Weather?") }

        assertEquals(thoughtfulReply, session.conversation.last())
    }

    @Test
    fun `events name the messages they belong to`() = runtimeTest {
        val session = session(thoughtfulModel)

        session.turn { send("Weather?") }

        val (question, reply) = session.messages.value
        assertEquals(question.id, events.of<KoogEvent.TurnStarted>().single().userMessageId)
        assertEquals(reply.id, events.of<KoogEvent.TurnCompleted>().single().assistantMessageId)
        assertEquals(listOf("Search"), events.of<KoogEvent.TurnCompleted>().single().toolNames)
    }

    @Test
    fun `the message in progress shows reasoning first and is null between turns`() = runtimeTest {
        val toolRuns = CompletableDeferred<Unit>()
        val mayFinish = CompletableDeferred<Unit>()
        val tool = TestTool("Search") { toolRuns.complete(Unit); mayFinish.await() }
        val session = session(thoughtfulModel) { phase("main", initial = true) { tool(tool) } }
        assertNull(session.inProgressMessage.value)

        val turn = session.turnId.value + 1
        session.send("Weather?")
        toolRuns.await()

        val inProgress = assertNotNull(session.inProgressMessage.value)
        assertEquals("ASSISTANT STREAMING: (Better look.), Let me check., Search?", inProgress.describe())
        assertEquals(inProgress, session.messages.value.last())

        mayFinish.complete(Unit)
        session.awaitTurn(turn)
        assertNull(session.inProgressMessage.value)
        assertEquals(inProgress.id, session.messages.value.last().id)
    }

    @Test
    fun `messages that wait are shown after the reply to the one before`() = runtimeTest {
        val isAsked = CompletableDeferred<Unit>()
        val mayReply = CompletableDeferred<Unit>()
        val model = ScriptedModel {
            isAsked.complete(Unit)
            mayReply.await()
            say("Re: ${it.userTexts.last()}")
        }
        val session = session(model)

        session.send("One")
        isAsked.await()
        session.send("Two")
        session.send("Three")
        assertEquals(
            listOf("USER COMPLETE: One", "ASSISTANT STREAMING: ", "USER SENDING: Two", "USER SENDING: Three"),
            session.conversation,
        )

        mayReply.complete(Unit)
        session.awaitTurns()
        assertEquals(
            listOf("One", "Re: One", "Two", "Re: Two", "Three", "Re: Three"),
            session.messages.value.map { it.textContent },
        )
    }

    @Test
    fun `a turn that the app starts has a reply without a question`() = runtimeTest {
        val session = session(ScriptedModel { say("Time for a break!") })

        session.turn { resumeAt("main", "session", null) }

        assertEquals(listOf("ASSISTANT COMPLETE: Time for a break!"), session.conversation)
    }

    // ── After a restart ────────────────────────────────────────────────────

    @Test
    fun `the conversation is back after a restart`() = runtimeTest {
        val session = session(thoughtfulModel)
        session.turn { send("Weather?") }

        val restarted = session(thoughtfulModel)

        assertEquals(session.messages.value, restarted.messages.first { it.isNotEmpty() })
    }

    @Test
    fun `when the app is killed during a turn the conversation shows what was done`() = runtimeTest {
        val isAskedAgain = CompletableDeferred<Unit>()
        val model = ScriptedModel {
            if (it.toolResults.isEmpty()) return@ScriptedModel call("Search")
            isAskedAgain.complete(Unit)
            awaitCancellation()
        }
        session(model).send("Weather?")
        isAskedAgain.await()

        // The first session is still hanging, so this is all that a new process would find.
        val restarted = session(ScriptedModel { say("It's sunny.") })

        restarted.messages.first { it.isNotEmpty() }
        assertEquals(listOf("USER COMPLETE: Weather?", "ASSISTANT ERROR: Search?, Search done"), restarted.conversation)
    }

    @Test
    fun `a session saved without a conversation shows the history`() = runtimeTest {
        session(thoughtfulModel).turn { send("Weather?") }
        store.save("session", store.load("session")!!.copy(transcript = emptyList()))

        val restarted = session(thoughtfulModel)

        restarted.messages.first { it.isNotEmpty() }
        assertEquals(listOf("USER COMPLETE: Weather?", thoughtfulReply), restarted.conversation)
    }

    // ── cancel ─────────────────────────────────────────────────────────────

    @Test
    fun `cancelling discards a reply that is being written`() = runtimeTest {
        val isWriting = CompletableDeferred<Unit>()
        val session = session(hangingModel(0 to { isWriting.complete(Unit) }))
        val finishes = Finishes(session)

        session.send("Hi")
        isWriting.await()
        session.cancel()
        finishes.await(1)

        assertEquals(listOf(FinishReason.CANCELLED), finishes.reasons)
        assertNull(finishes.messages.single())
        assertEquals(listOf("USER COMPLETE: Hi"), session.conversation)
        assertNull(session.inProgressMessage.value)
        assertIs<AgentActivity.Idle>(session.activity.value)
        assertEquals(1, events.of<KoogEvent.TurnCancelled>().size)
    }

    @Test
    fun `cancelling keeps what was done before`() = runtimeTest {
        val isAskedAgain = CompletableDeferred<Unit>()
        val model = ScriptedModel {
            when (it.index) {
                0 -> say("Let me check.") + call("Search")
                1 -> { isAskedAgain.complete(Unit); awaitCancellation() }
                else -> say("Searched already.")
            }
        }
        val session = session(model)
        val finishes = Finishes(session)

        session.send("Weather?")
        isAskedAgain.await()
        session.cancel()
        finishes.await(1)

        val kept = "ASSISTANT COMPLETE: Let me check., Search?, Search done"
        assertEquals(kept, session.conversation.last())
        assertEquals(kept, finishes.messages.single()?.describe())
        assertEquals(FinishReason.CANCELLED, finishes.messages.single()?.metadata?.finishReason)

        session.turn { send("And now?") }
        assertEquals("Searched already.", session.lastResponse.value)
    }

    @Test
    fun `cancelling also drops the messages that wait`() = runtimeTest {
        val isWriting = CompletableDeferred<Unit>()
        val session = session(hangingModel(0 to { isWriting.complete(Unit) }))
        val finishes = Finishes(session)

        session.send("One")
        isWriting.await()
        session.send("Two")
        session.cancel()
        finishes.await(2)

        assertEquals(listOf(FinishReason.CANCELLED, FinishReason.CANCELLED), finishes.reasons)
        assertEquals(listOf("USER COMPLETE: One", "USER ERROR: Two"), session.conversation)
    }

    @Test
    fun `cancelling when nothing runs does nothing`() = runtimeTest {
        val session = session(ScriptedModel { say("Hi!") })
        val finishes = Finishes(session)
        session.turn { send("Hi") }

        session.cancel()
        session.awaitTurns()

        assertEquals(listOf(FinishReason.STOP), finishes.reasons)
        assertIs<AgentActivity.Completed>(session.activity.value)
    }

    // ── onFinish ───────────────────────────────────────────────────────────

    @Test
    fun `onFinish gets the reply of a turn that is complete`() = runtimeTest {
        val session = session(ScriptedModel { say("Hi!") })
        val finishes = Finishes(session)

        session.turn { send("Hi") }
        finishes.await(1)

        assertEquals(listOf(FinishReason.STOP), finishes.reasons)
        assertEquals(session.messages.value.last(), finishes.messages.single())
    }

    @Test
    fun `onFinish tells when a reply is cut off`() = runtimeTest {
        for (reason in listOf("max_tokens", "length", "MAX_TOKENS")) {
            val session = session(ScriptedModel(finishReason = reason) { say("Once upon a") })
            val finishes = Finishes(session)

            session.turn { send("Tell me a story") }
            finishes.await(1)

            assertEquals(listOf(FinishReason.LENGTH), finishes.reasons, reason)
        }
    }

    @Test
    fun `onFinish gets what there is of a failed reply`() = runtimeTest {
        val session = session(ScriptedModel { if (it.index == 0) call("Search") else error("No connection") })
        val finishes = Finishes(session)

        session.turn { send("Weather?") }
        finishes.await(1)

        assertEquals(listOf(FinishReason.ERROR), finishes.reasons)
        assertEquals("ASSISTANT ERROR: Search?, Search done", finishes.messages.single()?.describe())
        assertEquals("No connection", session.error.value?.message)
    }

    @Test
    fun `a reply that failed right away stays as an empty message`() = runtimeTest {
        val session = session(ScriptedModel { error("No connection") })
        val finishes = Finishes(session)

        session.turn { send("Hi") }
        finishes.await(1)

        assertNull(finishes.messages.single())
        assertEquals(listOf("USER COMPLETE: Hi", "ASSISTANT ERROR: "), session.conversation)
    }

    @Test
    fun `onFinish reports being stuck and the fallback is part of the conversation`() = runtimeTest {
        val session = session(
            ScriptedModel { say("What?") },
            config = { stuckDetection { threshold = 2; fallbackMessage = "Try something else." } },
        )
        val finishes = Finishes(session)

        session.turn { send("Hm") }
        session.turn { send("Hm") }
        finishes.await(2)

        assertEquals(listOf(FinishReason.STOP, FinishReason.ERROR), finishes.reasons)
        assertEquals("ASSISTANT COMPLETE: Try something else.", session.conversation.last())
    }

    @Test
    fun `onFinish reports a turn that ends because the session is closed`() = runtimeTest {
        val isWriting = CompletableDeferred<Unit>()
        val screen = CoroutineScope(coroutineContext + Job(coroutineContext.job))
        val session = session(hangingModel(0 to { isWriting.complete(Unit) }), scope = screen)
        val finishes = Finishes(session)

        session.send("Hi")
        isWriting.await()
        screen.cancel()
        finishes.await(1)

        assertEquals(listOf(FinishReason.CANCELLED), finishes.reasons)
    }

    @Test
    fun `onFinish can send the next message`() = runtimeTest {
        val session = session(ScriptedModel { say("Re: ${it.userTexts.last()}") })
        session.onFinish = { _, _ -> if (session.messages.value.size < 4) session.send("Two") }

        session.send("One")

        session.messages.first { it.size == 4 && it.last().state == MessageState.COMPLETE }
        assertEquals(listOf("One", "Re: One", "Two", "Re: Two"), session.messages.value.map { it.textContent })
    }

    // ── regenerate ─────────────────────────────────────────────────────────

    /** Numbers its replies, to tell them apart. */
    private fun countingModel() = ScriptedModel { say("Reply ${it.index}") }

    @Test
    fun `regenerating replaces the last reply`() = runtimeTest {
        val model = countingModel()
        val session = session(model)
        session.turn { send("One") }
        session.turn { send("Two") }

        session.turn { regenerate() }

        assertEquals(listOf("One", "Reply 0", "Two", "Reply 2"), session.messages.value.map { it.textContent })
        assertEquals(listOf("One", "Two"), model.requests.last().userTexts)
        assertEquals(model.requests[1].prompt.messages.size, model.requests[2].prompt.messages.size)

        session.turn { regenerate() }
        session.turn { send("Three") }

        assertEquals(
            listOf("One", "Reply 0", "Two", "Reply 3", "Three", "Reply 4"),
            session.messages.value.map { it.textContent },
        )
        assertEquals(listOf("One", "Two", "Three"), model.requests.last().userTexts)
    }

    @Test
    fun `regenerating a turn with tools starts it over in the phase where it began`() = runtimeTest {
        val model = ScriptedModel { request ->
            when (request.phase) {
                "ready" -> call("transition_to_running")
                else -> say("Reply ${request.index}")
            }
        }
        val session = session(model) {
            phase("ready", initial = true) { onCondition("go", "running") }
            phase("running") { instructions { "Run." } }
        }
        session.turn { send("Go") }
        assertEquals("running", session.currentPhase.value)

        session.turn { regenerate() }

        assertEquals(listOf("ready", "running", "ready", "running"), model.requests.map { it.phase })
        assertEquals(listOf("Go"), model.requests.last().userTexts)
        assertEquals("Reply 3", session.messages.value.last().textContent)
        assertEquals(2, session.messages.value.size)
    }

    @Test
    fun `a failed turn can be tried again`() = runtimeTest {
        val session = session(ScriptedModel { if (it.index == 0) error("No connection") else say("Hi!") })
        session.turn { send("Hi") }

        session.turn { regenerate() }

        assertNull(session.error.value)
        assertEquals(listOf("USER COMPLETE: Hi", "ASSISTANT COMPLETE: Hi!"), session.conversation)
    }

    @Test
    fun `a cancelled turn can be tried again`() = runtimeTest {
        val isWriting = CompletableDeferred<Unit>()
        val model = ScriptedModel {
            if (it.index == 0) { isWriting.complete(Unit); awaitCancellation() }
            say("Hi!")
        }
        val session = session(model)
        val finishes = Finishes(session)
        session.send("Hi")
        isWriting.await()
        session.cancel()
        finishes.await(1)

        session.turn { regenerate() }

        assertEquals(listOf("USER COMPLETE: Hi", "ASSISTANT COMPLETE: Hi!"), session.conversation)
        assertEquals(listOf("Hi"), model.requests.last().userTexts)
    }

    @Test
    fun `the last reply can be regenerated after a restart`() = runtimeTest {
        val first = session(ScriptedModel { say("Old reply ${it.index}") })
        first.turn { send("One") }
        first.turn { send("Two") }
        val model = countingModel()
        val restarted = session(model)

        restarted.turn { regenerate() }

        assertEquals(listOf("One", "Old reply 0", "Two", "Reply 0"), restarted.messages.value.map { it.textContent })
        assertEquals(listOf("One", "Two"), model.requests.single().userTexts)
        assertTrue(model.requests.single().prompt.messages.none { "Old reply 1" in it.textContent() })
    }

    @Test
    fun `regenerating does nothing without a turn or while one is running`() = runtimeTest {
        val isWriting = CompletableDeferred<Unit>()
        val model = hangingModel(0 to { isWriting.complete(Unit) })
        val session = session(model)
        val finishes = Finishes(session)

        session.regenerate()
        session.awaitTurns()
        assertEquals(0, session.turnId.value)
        assertEquals(emptyList(), model.requests)

        session.send("Hi")
        session.regenerate()
        isWriting.await()
        session.regenerate()
        session.cancel()
        finishes.await(1)
        session.awaitTurns()

        assertEquals(1, model.requests.size)
        assertEquals(listOf(FinishReason.CANCELLED), finishes.reasons)
    }

    @Test
    fun `after reset there is nothing to regenerate`() = runtimeTest {
        val model = countingModel()
        val session = session(model)
        session.turn { send("One") }
        session.reset()
        session.awaitTurns()

        session.regenerate()
        session.awaitTurns()

        assertEquals(emptyList(), session.messages.value)
        assertEquals(1, model.requests.size)
    }

    @Test
    fun `regenerating goes back to the agent that was active`() = runtimeTest {
        val specialist = koogAgent("billing") {
            phases { phase("invoices", initial = true) { instructions { "Handle invoices." } } }
        }
        val model = ScriptedModel {
            if (it.phase == "reception") call("handoff_to_billing") else say("Reply ${it.index}")
        }
        @Suppress("UNCHECKED_CAST")
        val definition = koogCompose<Counter> {
            provider { ollama(model = "test") }
            initialState(Counter.serializer()) { Counter() }
            store { store }
            main { phases { phase("reception", initial = true) { tool(HandoffTool("billing", "For invoices")) } } }
            agents(specialist)
        } as KoogSession<Counter>
        val runner = SessionRunner(definition, "session", backgroundScope, testExecutor = model)
        runner.turn { send("My invoice is wrong") }
        assertEquals("billing", runner.activeAgentName.value)

        runner.turn { regenerate() }

        assertEquals(listOf("reception", "invoices", "reception", "invoices"), model.requests.map { it.phase })
        assertEquals(listOf("My invoice is wrong", "Reply 3"), runner.messages.value.map { it.textContent })
    }
}
