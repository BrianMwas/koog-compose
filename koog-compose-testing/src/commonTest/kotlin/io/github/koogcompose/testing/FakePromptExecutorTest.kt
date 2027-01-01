package io.github.koogcompose.testing

import io.github.koogcompose.session.AgentActivity
import io.github.koogcompose.session.KoogStateStore
import io.github.koogcompose.session.createPhaseSession
import io.github.koogcompose.session.isRunning
import io.github.koogcompose.session.koogCompose
import io.github.koogcompose.tool.PermissionLevel
import io.github.koogcompose.tool.StatefulTool
import io.github.koogcompose.tool.ToolResult
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals

/** Runs the fake model in a real [io.github.koogcompose.session.PhaseSession]. */
class FakePromptExecutorTest {

    private class AddTool(
        override val name: String,
        override val stateStore: KoogStateStore<List<String>>,
    ) : StatefulTool<List<String>>() {
        override val description = "Adds an item"
        override val permissionLevel = PermissionLevel.SAFE
        override suspend fun executeInternal(args: JsonObject): ToolResult {
            stateStore.update { it + name }
            return ToolResult.Success("added")
        }
    }

    @Test
    fun scriptsContinueAcrossPhaseChanges() = runTest {
        val definition = koogCompose<List<String>> {
            provider { ollama(model = "test") }
            initialState { emptyList() }
            phases {
                phase("plan", initial = true) {
                    tool(AddTool("AddPlan", stateStore))
                    onCondition("the plan is ready", "book")
                }
                phase("book") { tool(AddTool("AddBooking", stateStore)) }
            }
        }
        val model = fakePromptExecutor {
            on("Book a trip") {
                callTool("AddPlan")
                transitionTo("book")
                callTool("AddBooking")
                respondWith("Booked.")
            }
        }
        val session = definition.createPhaseSession(model, backgroundScope)

        session.send("Book a trip")
        val end = session.activity.first { it != AgentActivity.Idle && !it.isRunning }

        assertEquals(AgentActivity.Completed("Booked."), end)
        assertEquals("book", session.currentPhase.value)
        assertEquals(listOf("AddPlan", "AddBooking"), session.appState?.value)
        assertEquals(
            listOf("AddPlan", "transition_to_book", "AddBooking"),
            model.transcript.toolResults.map { it.toolName },
        )
    }
}
