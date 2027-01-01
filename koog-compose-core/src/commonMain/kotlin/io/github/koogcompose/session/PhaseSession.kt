package io.github.koogcompose.session

import ai.koog.prompt.executor.model.PromptExecutor
import io.github.koogcompose.event.EventHandlers
import io.github.koogcompose.event.KoogEvent
import io.github.koogcompose.layout.DefaultLayoutDirectiveProcessor
import io.github.koogcompose.provider.RetryingPromptExecutor
import io.github.koogcompose.security.AuditLogger
import io.github.koogcompose.security.PermissionManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Compose/ViewModel-friendly runtime for a single phase-aware agent.
 *
 * ## Activity state model
 * Exposes a three-layer state model inspired by Scion:
 *  - [activity] — the current [AgentActivity] (Idle, Reasoning, Thinking,
 *    Executing, WaitingForInput, Blocked, Completed, Failed)
 *  - [activityDetail] — freeform context for the current activity
 *  - [isRunning] — derived from activity for backward compatibility
 *
 * Sticky states (Blocked, Completed, Failed) persist until the next [send].
 *
 * ## Turns
 * Turns run one at a time, in the order of the [send] and [resumeAt] calls. Each one starts in the
 * phase that the last one ended in.
 *
 * ## Persistence
 * After every turn, the message history, the current phase and the tool call counts are saved to
 * [store], and a new session with the same [sessionId] continues from there. App state is included
 * when `initialState` was given a serializer.
 *
 * ## Reasoning support
 * When the provider emits [AIResponseChunk.ReasoningDelta], the activity
 * transitions to [AgentActivity.Reasoning] and reasoning tokens accumulate
 * in [activityDetail] and as a [MessagePart.Reasoning] in [inProgressMessage]. When reasoning ends
 * ([AIResponseChunk.TextDelta] arrives), activity transitions to [AgentActivity.Thinking]. Models that
 * don't emit reasoning tokens skip Reasoning entirely: Idle → Thinking.
 *
 * Claude only reasons when the provider is configured with `thinking = true`.
 */
public class PhaseSession<S>(
    public val context: KoogComposeContext<S>,
    executor: PromptExecutor,
    override val sessionId: String,
    store: SessionStore = InMemorySessionStore(),
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    private val strategyName: String = "koog-compose-phases",
    eventHandlers: EventHandlers = EventHandlers.Empty,
) : KoogSessionHandle {

    private val executor: PromptExecutor = RetryingPromptExecutor(executor, context.config.retryPolicy)

    /** Layout engine processor, non-null only when [KoogComposeContext.layoutEngineConfig] is set. */
    public val layoutProcessor: DefaultLayoutDirectiveProcessor? =
        context.layoutEngineConfig?.let { cfg ->
            DefaultLayoutDirectiveProcessor(cfg, scope)
        }

    private val core = SessionCore(
        sessionId = sessionId,
        scope = scope,
        store = store,
        config = context.config,
        initialPhase = context.activePhaseName ?: context.phaseRegistry.initialPhase?.name ?: "",
        eventHandlers = EventHandlers {
            onEvent { context.eventHandlers.dispatch(it) }
            if (eventHandlers !== context.eventHandlers) onEvent { eventHandlers.dispatch(it) }
        },
        stateStore = context.stateStore,
        stateCodec = context.stateSerializer?.let { StateCodec(it, context.stateMigration) },
        layoutProcessor = layoutProcessor,
        restorePhase = { _, phaseName -> context.phaseRegistry.resolve(phaseName)?.name },
    )

    override val messages: StateFlow<List<ChatMessage>> get() = core.messages
    override val inProgressMessage: StateFlow<ChatMessage?> get() = core.inProgressMessage
    override val activity: StateFlow<AgentActivity> get() = core.activity
    override val activityDetail: StateFlow<String> get() = core.activityDetail
    override val isRunning: StateFlow<Boolean> get() = core.isRunning
    override val error: StateFlow<Throwable?> get() = core.error
    override val responseStream: Flow<String> get() = core.responseStream
    override val events: SharedFlow<KoogEvent> get() = core.events
    override val toolCallCounts: StateFlow<Map<String, Int>> get() = core.toolCallCounts
    override val permissionManager: PermissionManager get() = core.permissionManager

    public val currentPhase: StateFlow<String> get() = core.currentPhase
    public val lastResponse: StateFlow<String?> get() = core.lastResponse
    public val turnId: StateFlow<Int> get() = core.turnId
    public val appState: StateFlow<S>? = context.stateStore?.stateFlow

    /** Records every approval, denial and guardrail violation of this session. */
    public val auditLogger: AuditLogger get() = core.auditLogger

    init {
        core.startRestoring()
    }

    override fun send(userMessage: String) {
        core.startTurn(userMessage, detectStuck = true, run = ::runAgent)
    }

    override var onFinish: ((finishReason: FinishReason, message: ChatMessage?) -> Unit)? by core::onFinish

    override fun regenerate() {
        core.regenerate(::runAgent)
    }

    override fun cancel() {
        core.cancel()
    }

    override suspend fun awaitTurns(): Unit = core.awaitTurns()

    override fun reset() {
        core.reset()
    }

    /** Continues in [phaseName] from the next turn on. */
    public fun forceTransitionTo(phaseName: String) {
        requirePhase(phaseName)
        core.forcePhase(phaseName)
    }

    override fun supportsResumeAt(): Boolean = true

    /**
     * Resume at a named [phaseName] from any external trigger — push notification,
     * deep link, background task.
     *
     * @param phaseName The phase to resume at.
     * @param sessionId The conversation to continue in, from this turn on. Blank keeps the current one.
     * @param userMessage Optional user message. When null, the model is told that the app resumed the
     *   conversation, and nothing is added to the history for the user.
     */
    override fun resumeAt(phaseName: String, sessionId: String, userMessage: String?) {
        requirePhase(phaseName)
        core.startTurn(
            message = userMessage,
            prepare = {
                if (sessionId.isNotBlank()) core.historyId = sessionId
                core.moveTo(phaseName)
            },
            run = ::runAgent,
        )
    }

    private suspend fun runAgent(input: String): String =
        core.runAgent(context, executor, strategyName, input)

    private fun requirePhase(phaseName: String) {
        requireNotNull(context.phaseRegistry.resolve(phaseName)) {
            "koog-compose: Phase '$phaseName' not found in registry."
        }
    }
}
