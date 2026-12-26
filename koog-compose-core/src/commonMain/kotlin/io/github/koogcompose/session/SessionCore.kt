package io.github.koogcompose.session

import ai.koog.prompt.executor.model.PromptExecutor
import io.github.koogcompose.event.EventHandlers
import io.github.koogcompose.event.KoogEvent
import io.github.koogcompose.event.confirmationRequested
import io.github.koogcompose.layout.DefaultLayoutDirectiveProcessor
import io.github.koogcompose.observability.AgentEvent
import io.github.koogcompose.phase.PhaseAwareAgent
import io.github.koogcompose.security.AuditLogger
import io.github.koogcompose.security.GuardedTool
import io.github.koogcompose.security.GuardrailEnforcer
import io.github.koogcompose.security.PermissionManager
import io.github.koogcompose.tool.ToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/**
 * What [PhaseSession] and [SessionRunner] have in common: running turns one at a time, reporting what
 * the agent is doing, asking the user for approval, and saving the session after every turn.
 *
 * The guardrails, the audit log and the pending approvals live here and not in the agent, because
 * every turn gets a new agent.
 *
 * @param restorePhase Picks up where a saved session left off. Returns the phase to continue in, or
 *   null when that phase no longer exists.
 * @param extraVars Saved along with the session, for [restorePhase] to read.
 * @param endsRunAfterTools Checked after tools have run. When true, the agent stops there instead of replying.
 * @param onToolSucceeded Called with the name of each tool that ran and wasn't denied.
 */
internal class SessionCore<S>(
    private val sessionId: String,
    scope: CoroutineScope,
    private val store: SessionStore,
    private val config: KoogConfig,
    private val initialPhase: String,
    private val eventHandlers: EventHandlers,
    private val stateStore: KoogStateStore<S>?,
    private val stateCodec: StateCodec<S>?,
    private val layoutProcessor: DefaultLayoutDirectiveProcessor? = null,
    private val restorePhase: (AgentSession) -> String?,
    private val extraVars: () -> Map<String, String> = { emptyMap() },
    private val endsRunAfterTools: () -> Boolean = { false },
    private val onToolSucceeded: (toolName: String) -> Unit = {},
) {
    // ── Observable state ───────────────────────────────────────────────────

    private val _activity = MutableStateFlow<AgentActivity>(AgentActivity.Idle)
    val activity: StateFlow<AgentActivity> = _activity.asStateFlow()

    private val _activityDetail = MutableStateFlow("")
    val activityDetail: StateFlow<String> = _activityDetail.asStateFlow()

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _currentPhase = MutableStateFlow(initialPhase)
    val currentPhase: StateFlow<String> = _currentPhase.asStateFlow()

    private val _lastResponse = MutableStateFlow<String?>(null)
    val lastResponse: StateFlow<String?> = _lastResponse.asStateFlow()

    private val _turnId = MutableStateFlow(0)
    val turnId: StateFlow<Int> = _turnId.asStateFlow()

    private val _error = MutableStateFlow<Throwable?>(null)
    val error: StateFlow<Throwable?> = _error.asStateFlow()

    private val _toolCallCounts = MutableStateFlow<Map<String, Int>>(emptyMap())
    val toolCallCounts: StateFlow<Map<String, Int>> = _toolCallCounts.asStateFlow()

    // Unlimited, so that a slow collector neither loses tokens nor holds up the turn.
    private val _responseStream = MutableSharedFlow<String>(extraBufferCapacity = Int.MAX_VALUE)
    val responseStream: Flow<String> = _responseStream.asSharedFlow()

    private val _events = MutableSharedFlow<KoogEvent>(extraBufferCapacity = Int.MAX_VALUE)
    val events: SharedFlow<KoogEvent> = _events.asSharedFlow()

    val auditLogger = AuditLogger()
    val permissionManager = PermissionManager(
        auditLogger = auditLogger,
        requireConfirmationForSensitive = config.requireConfirmationForSensitive,
    )

    /** The conversation whose messages the next turn continues. */
    var historyId: String = sessionId

    // ── Turn state ─────────────────────────────────────────────────────────

    private val turns = TurnQueue(scope)
    private var streamer = ResponseStreamer()
    private var isRestored = false
    private var isPhaseForced = false
    private var lastInput: String? = null
    private var sameInputCount = 0

    private val enforcer = GuardrailEnforcer(config.guardrails, auditLogger).apply {
        onConfirmationRequired = { tool, args ->
            val isApproved = permissionManager.confirm(tool, args) {
                onAgentEvent(confirmationRequested(tool, args, _turnId.value.toString(), _currentPhase.value))
            }
            showUnlessWaiting(AgentActivity.Executing(tool.name), tool.name)
            isApproved
        }
    }

    private val agentEvents = EventHandlers {
        onEvent { event ->
            // The agent reports the end of each run. A turn can take several, so it reports its own.
            if (event !is KoogEvent.TurnCompleted && event !is KoogEvent.TurnFailed) onAgentEvent(event)
        }
    }

    // ── Running turns ──────────────────────────────────────────────────────

    /**
     * Loads the saved session, so that its phase and app state show before the first turn.
     *
     * Call it once the owner is fully constructed.
     */
    fun startRestoring() {
        turns.submit {
            try {
                restore()
            } catch (e: Throwable) {
                // The first turn tries again, and reports the problem if it persists.
                if (e is CancellationException) currentCoroutineContext().ensureActive()
            }
        }
    }

    /**
     * Queues a turn.
     *
     * @param message The user's message, or null for a turn the app started by itself.
     * @param detectStuck Whether sending the same message over and over counts as being stuck.
     * @param prepare Runs right before the turn, after the ones queued before it.
     * @param run Runs the agent and returns its final reply.
     */
    fun startTurn(
        message: String?,
        detectStuck: Boolean = false,
        prepare: () -> Unit = {},
        run: suspend (input: String) -> String,
    ) {
        turns.submit {
            // First, so that whoever sees the new turn ID doesn't mistake the last turn's result for this one's.
            show(AgentActivity.Thinking)
            _error.value = null
            _turnId.value += 1
            try {
                // Before announcing the turn, because they decide which phase it starts in.
                val preparation = runCatching {
                    restore()
                    prepare()
                }
                if (_turnId.value == 1) report(AgentEvent.SessionStarted(sessionId, _currentPhase.value))
                dispatch(turnStarted(message.orEmpty()))
                preparation.getOrThrow()
                if (detectStuck && message != null && isStuckOn(message)) return@submit

                layoutProcessor?.beginTurn()
                streamer = ResponseStreamer(_responseStream, layoutProcessor, ::onChunk)
                val response = run(message ?: PROACTIVE_TURN_MESSAGE)
                save()
                _lastResponse.value = response
                dispatch(turnCompleted(response))
                show(AgentActivity.Completed(response), response)
            } catch (e: Throwable) {
                // The tools that did run may have changed the app state.
                runCatching { save() }
                if (e is CancellationException) currentCoroutineContext().ensureActive()
                fail(e)
            }
        }
    }

    /**
     * Runs one agent from the current phase until it replies without calling a tool.
     *
     * @param input The user's message, or empty to go on from the history.
     */
    suspend fun runAgent(
        context: KoogComposeContext<S>,
        executor: PromptExecutor,
        strategyName: String,
        input: String,
    ): String {
        val history = SessionStoreChatHistoryProvider(store, historyId)
        val agent = PhaseAwareAgent.build(
            context = context.withPhase(_currentPhase.value),
            promptExecutor = executor,
            historyProvider = history,
            strategyName = strategyName,
            streamer = streamer,
            streams = config.streamingEnabled,
            eventHandlers = agentEvents,
            currentTurnId = { _turnId.value.toString() },
            layoutProcessor = layoutProcessor,
            // koog only stores the history once the agent is done. If the turn fails or the app is
            // killed before that, the model has to know next time what its tools have already done.
            onModelCall = { messages ->
                history.store(historyId, messages)
                save()
            },
            shouldStop = endsRunAfterTools,
            guard = { GuardedTool(it, enforcer, sessionId = sessionId, eventSink = config.eventSink) },
        )
        return agent.run(input, historyId)
    }

    /** Stops the running turn and drops the ones queued behind it. */
    fun cancel() {
        turns.submit(cancelEarlier = true) {
            if (_activity.value.isRunning) show(AgentActivity.Idle)
        }
    }

    /** Cancels all turns and starts over. [onReset] runs once they have stopped. */
    fun reset(alsoDelete: List<String> = emptyList(), onReset: () -> Unit = {}) {
        turns.submit(cancelEarlier = true) {
            try {
                (alsoDelete + sessionId).forEach { store.delete(it) }
                onReset()
                isRestored = true
                isPhaseForced = false
                lastInput = null
                sameInputCount = 0
                historyId = sessionId
                _currentPhase.value = initialPhase
                _lastResponse.value = null
                _error.value = null
                _turnId.value = 0
                _toolCallCounts.value = emptyMap()
                show(AgentActivity.Idle)
            } catch (e: Throwable) {
                if (e is CancellationException) currentCoroutineContext().ensureActive()
                fail(e)
            }
        }
    }

    fun moveTo(phaseName: String) {
        _currentPhase.value = phaseName
    }

    /** Like [moveTo], for use outside of a turn: also wins over a saved phase that is still loading. */
    fun forcePhase(phaseName: String) {
        isPhaseForced = true
        moveTo(phaseName)
    }

    // ── Saving and restoring ───────────────────────────────────────────────

    private suspend fun restore() {
        if (isRestored) return
        val saved = store.load(sessionId)
        if (saved != null) {
            val state = saved.serializedState
            if (state != null && stateCodec != null) {
                stateStore?.set(stateCodec.decode(state, saved.serializedStateVersion))
            }
            saved.contextVars[HISTORY_ID_VAR]?.let { historyId = it }
            _toolCallCounts.value = saved.toolCallCounts
            val phase = restorePhase(saved)
            if (phase != null && !isPhaseForced) moveTo(phase)
        }
        isRestored = true
    }

    private suspend fun save() {
        // Saving what was never loaded would overwrite it.
        if (!isRestored) return
        // A turn often ends because its screen closes, which also cancels this coroutine.
        withContext(NonCancellable) {
            val now = currentTimeMs()
            val saved = store.load(sessionId) ?: AgentSession(
                sessionId = sessionId,
                currentPhaseName = "",
                messageHistory = emptyList(),
                createdAt = now,
                updatedAt = now,
            )
            val historyVars = if (historyId == sessionId) emptyMap() else mapOf(HISTORY_ID_VAR to historyId)
            val hasState = stateStore != null && stateCodec != null
            store.save(
                sessionId,
                saved.copy(
                    currentPhaseName = _currentPhase.value,
                    serializedState =
                        if (hasState) stateCodec.encode(stateStore.current) else saved.serializedState,
                    serializedStateVersion =
                        if (hasState) stateCodec.version else saved.serializedStateVersion,
                    contextVars = saved.contextVars - HISTORY_ID_VAR + historyVars + extraVars(),
                    toolCallCounts = _toolCallCounts.value,
                    updatedAt = now,
                )
            )
        }
    }

    // ── Activity ───────────────────────────────────────────────────────────

    // The activity changes last: whoever waits for it can then read the rest.
    fun show(activity: AgentActivity, detail: String = "") {
        _activityDetail.value = detail
        _activity.value = activity
        _isRunning.value = activity.isRunning
    }

    /** Shows [activity], unless a tool that runs in parallel is still waiting for the user. */
    private fun showUnlessWaiting(activity: AgentActivity, detail: String = "") {
        val pending = permissionManager.pendingConfirmation.value
        if (pending == null) show(activity, detail)
        else show(AgentActivity.WaitingForInput, pending.confirmationMessage)
    }

    private suspend fun onChunk(passIndex: Int, chunk: AIResponseChunk) {
        onAgentEvent(
            KoogEvent.ProviderChunkReceived(
                timestampMs = currentTimeMs(),
                turnId = _turnId.value.toString(),
                phaseName = _currentPhase.value,
                passIndex = passIndex,
                chunk = chunk,
            )
        )
    }

    private suspend fun onAgentEvent(event: KoogEvent) {
        when (event) {
            is KoogEvent.ProviderChunkReceived -> when (val chunk = event.chunk) {
                is AIResponseChunk.TextDelta -> appendDetail(AgentActivity.Thinking, chunk.text)
                is AIResponseChunk.ReasoningDelta -> appendDetail(AgentActivity.Reasoning, chunk.text)
                else -> Unit
            }
            is KoogEvent.ToolCallRequested ->
                showUnlessWaiting(AgentActivity.Executing(event.toolName), event.toolName)
            is KoogEvent.ToolConfirmationRequested ->
                showUnlessWaiting(AgentActivity.Executing(event.toolName), event.toolName)
            is KoogEvent.ToolExecutionCompleted -> {
                _toolCallCounts.update { it + (event.toolName to (it[event.toolName] ?: 0) + 1) }
                if (event.result is ToolResult.Success) onToolSucceeded(event.toolName)
                showUnlessWaiting(AgentActivity.Thinking)
            }
            is KoogEvent.PhaseTransitioned -> {
                val from = _currentPhase.value
                moveTo(event.toPhaseName)
                report(AgentEvent.PhaseTransitioned(sessionId = sessionId, from = from, to = event.toPhaseName))
            }
            else -> Unit
        }
        dispatch(event)
    }

    private fun appendDetail(activity: AgentActivity, text: String) {
        show(activity, if (_activity.value == activity) _activityDetail.value + text else text)
    }

    private suspend fun isStuckOn(message: String): Boolean {
        val stuck = config.stuckDetection ?: return false
        val phase = _currentPhase.value
        val input = "$phase:$message"
        sameInputCount = if (input == lastInput) sameInputCount + 1 else 1
        lastInput = input
        if (sameInputCount < stuck.threshold) return false

        sameInputCount = 0
        lastInput = null
        _lastResponse.value = stuck.fallbackMessage
        show(AgentActivity.Blocked, stuck.fallbackMessage)
        dispatch(
            KoogEvent.AgentStuck(
                timestampMs = currentTimeMs(),
                turnId = _turnId.value.toString(),
                phaseName = phase,
                consecutiveCount = stuck.threshold,
                fallbackMessage = stuck.fallbackMessage,
            )
        )
        report(
            AgentEvent.AgentStuck(
                sessionId = sessionId,
                phase = phase,
                consecutiveCount = stuck.threshold,
                fallbackMessage = stuck.fallbackMessage,
            )
        )
        return true
    }

    private suspend fun fail(e: Throwable) {
        val message = e.message ?: "Unknown error"
        val turnId = _turnId.value.toString()
        _error.value = e
        dispatch(
            KoogEvent.TurnFailed(
                timestampMs = currentTimeMs(),
                turnId = turnId,
                phaseName = _currentPhase.value,
                message = message,
            )
        )
        report(
            AgentEvent.TurnFailed(
                sessionId = sessionId,
                phase = _currentPhase.value,
                turnId = turnId,
                message = message,
            )
        )
        show(AgentActivity.Failed(e), message)
    }

    private fun turnStarted(text: String) = KoogEvent.TurnStarted(
        timestampMs = currentTimeMs(),
        turnId = _turnId.value.toString(),
        phaseName = _currentPhase.value,
        userMessageId = _turnId.value.toString(),
        text = text,
        attachmentCount = 0,
    )

    private fun turnCompleted(response: String) = KoogEvent.TurnCompleted(
        timestampMs = currentTimeMs(),
        turnId = _turnId.value.toString(),
        phaseName = _currentPhase.value,
        assistantMessageId = response,
        toolNames = emptyList(),
    )

    private suspend fun dispatch(event: KoogEvent) {
        _events.emit(event)
        eventHandlers.dispatch(event)
    }

    private suspend fun report(event: AgentEvent) {
        try {
            config.eventSink.emit(event)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // An observer should not be able to break the turn.
        }
    }

    private companion object {
        const val HISTORY_ID_VAR = "koog-compose.history_id"
    }
}
