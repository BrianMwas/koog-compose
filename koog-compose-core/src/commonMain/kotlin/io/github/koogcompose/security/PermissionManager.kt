package io.github.koogcompose.security

import io.github.koogcompose.tool.PermissionLevel
import io.github.koogcompose.tool.SecureTool
import io.github.koogcompose.tool.ToolResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.serialization.json.JsonObject

/**
 * The result of a permission check for a tool execution.
 */
public sealed class PermissionCheckResult {
    public object Granted : PermissionCheckResult()
    public data class RequiresConfirmation(
        val toolName: String,
        val confirmationMessage: String,
        val permissionLevel: PermissionLevel
    ) : PermissionCheckResult()
    public data class Denied(val reason: String) : PermissionCheckResult()
}

/**
 * Details about a tool execution that is waiting for user confirmation.
 *
 * @param id Tells apart requests that are otherwise equal, such as the same payment asked for twice.
 */
public data class PendingConfirmation(
    val tool: SecureTool,
    val args: JsonObject,
    val confirmationMessage: String,
    val permissionLevel: PermissionLevel,
    val id: Long = 0,
)

/**
 * Manages tool execution permissions and user confirmations.
 *
 * Tools that run in parallel can ask at the same time. Requests are answered one by one, in the
 * order they were made: [pendingConfirmation] is always the oldest unanswered one.
 */
public class PermissionManager(
    private val auditLogger: AuditLogger,
    private val requireConfirmationForSensitive: Boolean = true,
    private val userId: String? = null
) {
    private class Request(
        val confirmation: PendingConfirmation,
        val execute: suspend () -> ToolResult,
    ) {
        val result = CompletableDeferred<ToolResult>()
    }

    private val queue = MutableStateFlow<List<Request>>(emptyList())
    private val lastId = MutableStateFlow(0L)

    private val _pendingConfirmation = MutableStateFlow<PendingConfirmation?>(null)

    /** The confirmation to show the user now, if any. Answering it brings up the next one. */
    public val pendingConfirmation: StateFlow<PendingConfirmation?> = _pendingConfirmation.asStateFlow()

    /**
     * Checks if a tool can be executed with the given arguments.
     */
    public fun check(tool: SecureTool, args: JsonObject): PermissionCheckResult {
        return when (tool.permissionLevel) {
            PermissionLevel.SAFE -> PermissionCheckResult.Granted
            PermissionLevel.SENSITIVE -> {
                if (requireConfirmationForSensitive) {
                    PermissionCheckResult.RequiresConfirmation(
                        toolName = tool.name,
                        confirmationMessage = tool.confirmationMessage(args),
                        permissionLevel = PermissionLevel.SENSITIVE
                    )
                } else {
                    PermissionCheckResult.Granted
                }
            }
            PermissionLevel.CRITICAL -> PermissionCheckResult.RequiresConfirmation(
                toolName = tool.name,
                confirmationMessage = tool.confirmationMessage(args),
                permissionLevel = PermissionLevel.CRITICAL
            )
        }
    }

    /**
     * Suspends until the user confirms or denies the tool execution.
     *
     * @param onQueued Called once the request is waiting for an answer.
     */
    internal suspend fun requestConfirmation(
        tool: SecureTool,
        args: JsonObject,
        onQueued: suspend () -> Unit = {},
        executeBlock: suspend () -> ToolResult
    ): ToolResult {
        val request = Request(
            confirmation = PendingConfirmation(
                tool = tool,
                args = args,
                confirmationMessage = tool.confirmationMessage(args),
                permissionLevel = tool.permissionLevel,
                id = lastId.updateAndGet { it + 1 },
            ),
            execute = executeBlock,
        )
        queue.update { it + request }
        showOldest()
        try {
            onQueued()
            return request.result.await()
        } finally {
            // Only still queued if this coroutine was cancelled while waiting.
            queue.update { it - request }
            showOldest()
        }
    }

    /**
     * Suspends until the user approves or denies [tool].
     *
     * This is used by the AIAgent guardrail bridge, where the confirmation gate
     * happens before the guarded tool is allowed to execute.
     */
    public suspend fun requestApproval(
        tool: SecureTool,
        args: JsonObject,
    ): Boolean {
        val result = requestConfirmation(tool, args) {
            ToolResult.Success("User confirmed ${tool.name}")
        }
        return result !is ToolResult.Denied
    }

    /** Whether [tool] may run: right away if [check] allows it, otherwise once the user has approved it. */
    internal suspend fun confirm(
        tool: SecureTool,
        args: JsonObject,
        onQueued: suspend () -> Unit,
    ): Boolean =
        check(tool, args) is PermissionCheckResult.Granted ||
            requestConfirmation(tool, args, onQueued) { ToolResult.Success("User confirmed ${tool.name}") } !is ToolResult.Denied

    /**
     * Approves the tool execution in [pendingConfirmation].
     */
    public suspend fun onUserConfirmed(): ToolResult =
        answer(_pendingConfirmation.value) { it.execute() }

    /**
     * Approves [confirmation], and nothing else if it is no longer waiting.
     *
     * Prefer this over the no-argument overload when the user answers a prompt that stays on screen,
     * so that a late or repeated tap can't approve the request that came after it.
     */
    public suspend fun onUserConfirmed(confirmation: PendingConfirmation): ToolResult =
        answer(confirmation) { it.execute() }

    /**
     * Rejects the tool execution in [pendingConfirmation].
     */
    public suspend fun onUserDenied(): ToolResult =
        answer(_pendingConfirmation.value) { USER_DENIED }

    /** Rejects [confirmation], and nothing else if it is no longer waiting. */
    public suspend fun onUserDenied(confirmation: PendingConfirmation): ToolResult =
        answer(confirmation) { USER_DENIED }

    /** Returns true if there is a tool execution waiting for confirmation. */
    public val hasPendingConfirmation: Boolean
        get() = _pendingConfirmation.value != null

    /** Dismisses every waiting confirmation. The tools behind them are denied. */
    public fun clearPending() {
        val dismissed = queue.getAndUpdate { emptyList() }
        showOldest()
        dismissed.forEach { it.result.complete(ToolResult.Denied("Confirmation dismissed")) }
    }

    private suspend fun answer(
        confirmation: PendingConfirmation?,
        decide: suspend (Request) -> ToolResult,
    ): ToolResult {
        val request = confirmation?.let { take(it.id) }
            ?: return ToolResult.Denied("No pending confirmation")
        try {
            val result = executeAndAudit(request.confirmation.tool.name, request.confirmation.args) {
                decide(request)
            }
            request.result.complete(result)
            return result
        } catch (e: Throwable) {
            request.result.completeExceptionally(e)
            throw e
        }
    }

    /** Removes the request with [id] from the queue. Of several callers, only one gets it. */
    private fun take(id: Long): Request? {
        while (true) {
            val waiting = queue.value
            val request = waiting.firstOrNull { it.confirmation.id == id } ?: return null
            if (queue.compareAndSet(waiting, waiting - request)) {
                showOldest()
                return request
            }
        }
    }

    private fun showOldest() {
        // The queue can change on another thread between reading and publishing, so check again after.
        do {
            val oldest = queue.value.firstOrNull()
            _pendingConfirmation.value = oldest?.confirmation
        } while (queue.value.firstOrNull() !== oldest)
    }

    private suspend fun executeAndAudit(
        toolName: String,
        args: JsonObject,
        executeBlock: suspend () -> ToolResult
    ): ToolResult {
        val result = executeBlock()
        when (result) {
            is ToolResult.Success -> auditLogger.logApproved(toolName, args.toString(), userId)
            is ToolResult.Failure -> auditLogger.logFailed(toolName, args.toString(), result.message, userId)
            is ToolResult.Denied -> auditLogger.logDenied(toolName, args.toString(), result.reason, userId)
            is ToolResult.Structured<*> -> auditLogger.logApproved(toolName, args.toString(), userId)
        }
        return result
    }

    private companion object {
        val USER_DENIED = ToolResult.Denied("User denied confirmation")
    }
}
