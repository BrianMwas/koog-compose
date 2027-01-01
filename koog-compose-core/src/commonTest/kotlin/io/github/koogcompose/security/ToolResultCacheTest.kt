package io.github.koogcompose.security

import io.github.koogcompose.observability.AgentEvent
import io.github.koogcompose.observability.EventSink
import io.github.koogcompose.session.InMemorySessionStore
import io.github.koogcompose.session.PhaseSession
import io.github.koogcompose.session.ScriptedModel
import io.github.koogcompose.session.TURN_TIMEOUT
import io.github.koogcompose.session.TestTool
import io.github.koogcompose.session.awaitConfirmation
import io.github.koogcompose.session.awaitTurn
import io.github.koogcompose.session.call
import io.github.koogcompose.session.say
import io.github.koogcompose.session.testContext
import io.github.koogcompose.session.turn
import io.github.koogcompose.tool.PermissionLevel
import io.github.koogcompose.tool.SecureTool
import io.github.koogcompose.tool.ToolResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class ToolResultCacheTest {

    private val events = mutableListOf<AgentEvent>()
    private val hits get() = events.filterIsInstance<AgentEvent.ToolCacheHit>()
    private val sink = object : EventSink {
        override suspend fun emit(event: AgentEvent) {
            events += event
        }
    }

    private var now = 1_000_000L
    private val cache = ToolResultCache { now }

    /** Returns "1", "2" and so on. */
    private class CountingTool(
        override val cacheTtl: Duration?,
        private val reply: (Int) -> ToolResult = { ToolResult.Success("$it") },
    ) : SecureTool {
        var runs = 0
        override val name = "Count"
        override val description = "Counts"
        override val permissionLevel = PermissionLevel.SAFE
        override suspend fun execute(args: JsonObject): ToolResult = reply(++runs)
    }

    private fun guarded(tool: SecureTool) =
        GuardedTool(tool, GuardrailEnforcer(Guardrails.Default, AuditLogger()), sessionId = "s", eventSink = sink, cache = cache)

    private fun args(city: String) = JsonObject(mapOf("city" to JsonPrimitive(city)))

    private suspend fun GuardedTool.output(city: String = "Nairobi") = (execute(args(city)) as ToolResult.Success).output

    @Test
    fun `a result is used again until it expires`() = runTest {
        val tool = guarded(CountingTool(cacheTtl = 30.seconds))

        assertEquals("1", tool.output())
        now += 29_000
        assertEquals("1", tool.output())
        now += 1_000
        assertEquals("2", tool.output())

        assertEquals(listOf(29_000L), hits.map { it.ageMs })
        assertEquals(listOf("s" to "Count"), hits.map { it.sessionId to it.toolName })
        assertEquals(2, events.filterIsInstance<AgentEvent.ToolCalled>().size)
    }

    @Test
    fun `other arguments get their own result`() = runTest {
        val tool = guarded(CountingTool(cacheTtl = 30.seconds))

        assertEquals(listOf("1", "2", "1"), listOf(tool.output("Nairobi"), tool.output("Lagos"), tool.output("Nairobi")))
    }

    @Test
    fun `tools without a cacheTtl always run`() = runTest {
        val tool = guarded(CountingTool(cacheTtl = null))

        assertEquals(listOf("1", "2"), listOf(tool.output(), tool.output()))
        assertEquals(emptyList(), hits)
    }

    @Test
    fun `a failure is not kept`() = runTest {
        val tool = CountingTool(30.seconds) { if (it == 1) ToolResult.Failure("No signal") else ToolResult.Success("$it") }

        assertIs<ToolResult.Failure>(guarded(tool).execute(args("Nairobi")))
        assertEquals("2", guarded(tool).output())
    }

    @Test
    fun `a ttl can be infinite`() = runTest {
        val tool = guarded(CountingTool(cacheTtl = Duration.INFINITE))

        tool.output()
        now += 1_000_000_000_000
        assertEquals("1", tool.output())
    }

    // ── In a session ───────────────────────────────────────────────────────

    /** Calls the tool in every turn. */
    private fun model() = ScriptedModel { if (it.toolResults.isEmpty()) call("Locate") else say(it.toolResults.single()) }

    private fun TestScope.session(tool: TestTool, id: String = "session") = PhaseSession(
        testContext(config = { eventSink = sink; retry { maxAttempts = 1 } }) { phase("main", initial = true) { tool(tool) } },
        model(),
        sessionId = id,
        store = InMemorySessionStore(),
        scope = backgroundScope,
    )

    @Test
    fun `a result is kept for later turns of the same session only`() = runTest(timeout = TURN_TIMEOUT) {
        val tool = TestTool("Locate", cacheTtl = 10.minutes)
        val session = session(tool)

        session.turn { send("Where am I?") }
        session.turn { send("And now?") }
        assertEquals(1, tool.runs)
        assertEquals("Locate done", session.lastResponse.value)
        assertEquals(1, hits.size)

        session(tool, id = "other").turn { send("Where am I?") }
        assertEquals(2, tool.runs)

        session.reset()
        session.awaitTurns()
        session.turn { send("Where am I?") }
        assertEquals(3, tool.runs)
    }

    @Test
    fun `the user isn't asked again for a result they already approved`() = runTest(timeout = TURN_TIMEOUT) {
        val tool = TestTool("Locate", PermissionLevel.SENSITIVE, cacheTtl = 10.minutes)
        val session = session(tool)

        session.send("Where am I?")
        session.permissionManager.onUserConfirmed(session.awaitConfirmation())
        session.awaitTurn(1)
        session.turn { send("And now?") }

        assertEquals(1, tool.runs)
        assertEquals("Locate done", session.lastResponse.value)
    }
}
