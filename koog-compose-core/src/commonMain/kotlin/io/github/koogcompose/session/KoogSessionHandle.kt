package io.github.koogcompose.session

import io.github.koogcompose.event.KoogEvent
import io.github.koogcompose.security.PermissionManager
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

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
     * The conversation, including the reply that is being written and messages that wait for their
     * turn ([MessageState.SENDING]). Saved with the session, so it's back after a restart.
     */
    public val messages: StateFlow<List<ChatMessage>>

    /** The reply that is being written, null between turns. It is part of [messages], too. */
    public val inProgressMessage: StateFlow<ChatMessage?>

    /**
     * Called once at the end of every turn, with the reply if there is one. A message that [cancel]
     * drops before its turn comes counts as a cancelled turn.
     *
     * - [FinishReason.STOP] and [FinishReason.LENGTH]: the turn is complete.
     * - [FinishReason.CANCELLED]: [cancel] or [reset] was called, or the session's scope was closed.
     * - [FinishReason.ERROR]: the turn failed, see [error], or the agent is stuck.
     *
     * Runs in the session's coroutine scope. The turn is over by then, so calling [send] and
     * [regenerate] in here works.
     */
    public var onFinish: ((finishReason: FinishReason, message: ChatMessage?) -> Unit)?

    /**
     * Token-by-token stream of the agent's current response.
     * Only emits visible text. For reasoning, see [inProgressMessage].
     */
    public val responseStream: Flow<String>

    /**
     * Everything that happens in this session, in order.
     *
     * Unlike [activity], which only holds the latest value, this doesn't skip anything. Every turn
     * begins with [KoogEvent.TurnStarted] and ends with one of [KoogEvent.TurnCompleted],
     * [KoogEvent.TurnFailed], [KoogEvent.TurnCancelled] and [KoogEvent.AgentStuck].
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
     * messages that were queued behind it.
     *
     * What the agent was writing is discarded. What it said and did before, in the same turn, stays:
     * tools that have run can't be undone.
     */
    public fun cancel()

    /**
     * Replaces the last reply: sends the last user message again, from where the conversation was before
     * it. Also works for a reply that failed or was cancelled. Does nothing while a turn is running or
     * waiting, or when there hasn't been one.
     *
     * The agent doesn't know about its first attempt. What the tools have done then is not undone, and
     * they may run again.
     */
    public fun regenerate()

    /**
     * Waits until all turns that were started so far are over, for example in a background task that
     * the system stops as soon as it returns. Don't call it from within a turn.
     */
    public suspend fun awaitTurns() {
        isRunning.first { !it }
    }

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
