package io.github.koogcompose.phase

import ai.koog.agents.core.agent.singleRunStrategy
import io.github.koogcompose.security.PermissionManager
import io.github.koogcompose.security.AuditLogger
import io.github.koogcompose.session.ScriptedModel
import io.github.koogcompose.session.TURN_TIMEOUT
import io.github.koogcompose.session.TestTool
import io.github.koogcompose.session.call
import io.github.koogcompose.session.say
import io.github.koogcompose.session.testContext
import io.github.koogcompose.tool.PermissionLevel
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class KoogRoutineTest {

    private val pay = TestTool("Pay", PermissionLevel.SENSITIVE)
    private val context = testContext(globalTools = listOf(pay)) { phase("main", initial = true) {} }
    private val routine = KoogRoutine("pay", singleRunStrategy())
    private val model = ScriptedModel { if (it.toolResults.isEmpty()) call("Pay") else say(it.toolResults.single()) }

    @Test
    fun `a sensitive tool doesn't run when nobody can be asked`() = runTest(timeout = TURN_TIMEOUT) {
        routine.toAgent(context, model).run("Pay Ana")

        assertEquals(0, pay.runs)
    }

    @Test
    fun `a sensitive tool runs once the user approves`() = runTest(timeout = TURN_TIMEOUT) {
        val permissions = PermissionManager(AuditLogger())
        val run = async { routine.toAgent(context, model, permissions).run("Pay Ana") }

        permissions.onUserConfirmed(permissions.pendingConfirmation.first { it != null }!!)
        run.await()

        assertEquals(1, pay.runs)
    }
}
