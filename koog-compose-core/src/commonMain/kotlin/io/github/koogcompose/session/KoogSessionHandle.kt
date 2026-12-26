package io.github.koogcompose.session

import io.github.koogcompose.event.KoogEvent
import io.github.koogcompose.security.PermissionManager
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Unified runtime interface for both single-agent ([PhaseSession]) and
 * multi-agent ([SessionRunner]) flows.
 *
 * `rememberChatState` accepts any [KoogSessionHandle] — the Compose layer
 * never needs to know whether it is talking to one agent or many.
 *
 * ## State model
 * The handle exposes a three-layer state model inspired by Scion:
 *
 *  1. **Lifecycle** — [isRunning]: Boolean. Derived from [activity]. True while
 *     the agent is actively processing. False when idle or in a sticky terminal state.
 *
 *  2. **Activity** — [activity]: [AgentActivity]. What the agent is doing:
 *     Idle, Reasoning, Thinking, Executing, WaitingForInput, Blocked, Completed, Failed.
 *     Sticky states (Blocked, Completed, Failed) persist until the next [send].
 *
 *  3. **Detail** — [activityDetail]: String. Freeform context for the current activity.
 *     Contents vary by activity:
 *     - Reasoning    → accumulated reasoning text
 *     - Thinking     → partial response text
 *     - Executing    → tool name
 *     - WaitingForInput → confirmation message
 *     - Blocked      → fallback message
 *     - Completed    → final response
 *     - Failed       → error message
 */
public interface KoogSessionHandle {

    /** Stable conversation identifier. */
    public val sessionId: String

    /**
     * Current cognitive activity of the agent.
     * Sticky states ([AgentActivity.Blocked], [AgentActivity.Completed],
     * [AgentActivity.Failed]) persist until the next [send].
     */
    public val activity: StateFlow<AgentActivity>

    /**
     * Freeform detail string for the current [activity].
     * See [KoogSessionHandle] kdoc for contents by activity type.
     */
    public val activityDetail: StateFlow<String>

    /**
     * True while the agent is actively processing a turn.
     * Derived from [activity] — convenience for existing code that checks isRunning.
     */
    public val isRunning: StateFlow<Boolean>

    /**
     * Non-null when the last turn failed after all retry attempts.
     * Prefer observing [activity] as [AgentActivity.Failed] instead — this is
     * kept for backward compatibility.
     */
    public val error: StateFlow<Throwable?>

    /**
     * Token-by-token stream of the agent's current response.
     * Only emits visible text. For reasoning, see [activityDetail] or [events].
     */
    public val responseStream: Flow<String>

    /**
     * Everything that happens in this session, in order.
     *
     * Unlike [activity], which only holds the latest value, this doesn't skip anything. Every turn
     * begins with [KoogEvent.TurnStarted]. Unless it is cancelled, it ends with one of
     * [KoogEvent.TurnCompleted], [KoogEvent.TurnFailed] and [KoogEvent.AgentStuck].
     */
    public val events: SharedFlow<KoogEvent>

    /**
     * Optional tool confirmation manager for runtimes that execute guarded tools.
     *
     * UI adapters observe this to surface SENSITIVE/CRITICAL tool approvals for
     * AIAgent-backed sessions.
     */
    public val permissionManager: PermissionManager?
        get() = null

    /**
     * Sends a user message and starts a new agent turn.
     * Clears any sticky activity state ([Blocked], [Completed], [Failed])
     * before starting the new turn. While another turn is running, the message waits for it.
     * Returns immediately — observe [activity] and [responseStream] for progress.
     */
    public fun send(userMessage: String)

    /**
     * Stops the current turn, including a tool that is running or waiting for approval, and drops the
     * messages that were queued behind it. What was said and done until then stays in the history.
     */
    public fun cancel()

    /**
     * Clears persisted session state and resets the runtime to its initial
     * configuration. The next [send] starts a fresh conversation.
     */
    public fun reset()

    /**
     * Resume the agent at a named [phaseName] from any external trigger —
     * push notification, deep link, background task.
     *
     * Only supported by multi-agent ([SessionRunnerHandle]) and
     * single-agent phase-aware ([PhaseSessionHandle]) runtimes. The default
     * implementation throws [UnsupportedOperationException].
     *
     * @param phaseName The phase to resume at.
     * @param sessionId Override the conversation ID.
     * @param userMessage Optional user message. When null, no message is
     *   injected into the conversation history.
     */
    @Suppress("UNUSED_PARAMETER")
    public fun resumeAt(phaseName: String, sessionId: String, userMessage: String?) {
        throw UnsupportedOperationException("resumeAt is not supported by this session handle.")
    }

    /**
     * Tool call frequency for the current session.
     *
     * Maps each tool name to the number of times it has been called
     * in this session. Useful for analytics, usage quotas, and
     * detecting tool call loops.
     *
     * Updated after each [KoogEvent.ToolExecutionCompleted].
     * Default returns a permanently-empty frozen flow; override in
     * concrete handles that track tool usage ([PhaseSessionHandle],
     * [SessionRunnerHandle]).
     */
    public val toolCallCounts: StateFlow<Map<String, Int>>
        get() = NO_OP_TOOL_CALL_COUNTS

    /**
     * Returns true if this handle supports [resumeAt].
     * Check this before calling [resumeAt] to avoid an
     * [UnsupportedOperationException] at runtime.
     *
     * Returns false by default; overridden by [PhaseSessionHandle]
     * and [SessionRunnerHandle].
     */
    public fun supportsResumeAt(): Boolean = false

    public companion object {
        private val NO_OP_TOOL_CALL_COUNTS: StateFlow<Map<String, Int>> =
            MutableStateFlow(emptyMap<String, Int>()).asStateFlow()
    }
}
