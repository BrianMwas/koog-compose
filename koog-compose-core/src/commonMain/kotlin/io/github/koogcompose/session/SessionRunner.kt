package io.github.koogcompose.session

import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.model.PromptExecutor
import io.github.koogcompose.event.KoogEvent
import io.github.koogcompose.phase.StructuredPhaseExecutor
import io.github.koogcompose.phase.allTools
import io.github.koogcompose.phase.phaseOutput
import io.github.koogcompose.provider.RetryingPromptExecutor
import io.github.koogcompose.provider.buildExecutor
import io.github.koogcompose.provider.resolveModel
import io.github.koogcompose.security.AuditLogger
import io.github.koogcompose.security.PermissionManager
import io.github.koogcompose.tool.HandoffContext
import io.github.koogcompose.tool.HandoffTool
import io.github.koogcompose.tool.handoffToolName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Thrown when [resumeAt] targets a phase that no agent in the session owns. */
public class UnknownPhaseException(phaseName: String) :
    IllegalArgumentException("Phase '$phaseName' not found in any registered agent.")

/**
 * Multi-agent runtime for a [KoogSession].
 *
 * Exposes the same three-layer activity state model as [PhaseSession]:
 * [activity], [activityDetail], and derived [isRunning]. Turns and persistence
 * also work the same way.
 *
 * On handoff, activity transitions through Executing("handoff_to_x") and
 * then resets to Thinking when the specialist agent takes over, so the UI
 * always reflects which agent is active and what it is doing. The specialist
 * stays active for the turns that follow.
 */
public class SessionRunner<S>(
    internal val session: KoogSession<S>,
    override val sessionId: String,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    /**
     * Optional executor for testing. When null, built from the session's
     * provider config — the normal production path.
     */
    private val testExecutor: PromptExecutor? = null,
) : KoogSessionHandle {

    /** By agent name: an agent can have its own provider. */
    private val executors = mutableMapOf<String, PromptExecutor>()

    private val _activeAgentName = MutableStateFlow(session.mainAgent.name)
    public val activeAgentName: StateFlow<String> = _activeAgentName.asStateFlow()

    private var activeAgent: KoogAgentDefinition = session.mainAgent
    private var pendingHandoffTarget: String? = null

    private val core = SessionCore(
        sessionId = sessionId,
        scope = scope,
        store = session.store,
        config = session.config.toKoogConfig(),
        initialPhase = session.mainAgent.initialPhaseName,
        eventHandlers = session.eventHandlers,
        stateStore = session.stateStore,
        stateCodec = session.stateSerializer?.let { StateCodec(it, session.stateMigration) },
        restorePhase = ::restorePhase,
        extraVars = { mapOf(ACTIVE_AGENT_VAR to activeAgent.name) },
        endsRunAfterTools = { pendingHandoffTarget != null },
        onToolSucceeded = { toolName ->
            if (toolName.startsWith(HANDOFF_PREFIX)) pendingHandoffTarget = toolName.removePrefix(HANDOFF_PREFIX)
        },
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
    public val appState: StateFlow<S>? = session.stateStore?.stateFlow

    /** Records every approval, denial and guardrail violation of this session. */
    public val auditLogger: AuditLogger get() = core.auditLogger

    init {
        core.startRestoring()
    }

    // ── KoogSessionHandle ──────────────────────────────────────────────────

    override fun send(userMessage: String) {
        core.startTurn(userMessage, run = ::runTurn)
    }

    override var onFinish: ((finishReason: FinishReason, message: ChatMessage?) -> Unit)? by core::onFinish

    override fun regenerate() {
        core.regenerate(::runTurn)
    }

    override fun cancel() {
        core.cancel()
    }

    override suspend fun awaitTurns(): Unit = core.awaitTurns()

    override fun reset() {
        core.reset(alsoDelete = session.agentRegistry.values.map(::separateHistoryId)) {
            activate(session.mainAgent)
        }
    }

    override fun supportsResumeAt(): Boolean = true

    /**
     * Resume the agent at a named [phaseName] from any external trigger —
     * push notification, deep link, background task.
     *
     * Lives entirely in commonMain; all platform triggers converge to this
     * one call. The session must already have a registered agent (main or
     * specialist) that owns the given phase.
     *
     * @param phaseName The phase to resume at.
     * @param sessionId The conversation to continue in, from this turn on. Blank means the main one.
     * @param userMessage Optional user message to feed into the turn. When null, the model is told that
     *   the app resumed the conversation, and nothing is added to the history for the user.
     */
    override fun resumeAt(phaseName: String, sessionId: String, userMessage: String?) {
        core.startTurn(
            message = userMessage,
            prepare = {
                activate(resolveAgentForPhase(phaseName) ?: throw UnknownPhaseException(phaseName))
                core.historyId = sessionId.ifBlank { this.sessionId }
                core.moveTo(phaseName)
            },
            run = ::runTurn,
        )
    }

    // ── Turn execution ─────────────────────────────────────────────────────

    private suspend fun runTurn(input: String): String {
        val maxAgents = minOf(session.config.maxAgentIterations, MAX_AGENTS_PER_TURN)
        var agentInput = input
        repeat(maxAgents) {
            pendingHandoffTarget = null
            val response = core.runAgent(
                context = session.contextFor(activeAgent),
                executor = executorFor(activeAgent),
                strategyName = "session-${activeAgent.name}",
                input = agentInput,
            )
            val historyId = core.historyId
            handOffTo(pendingHandoffTarget ?: return response)
            // An agent that continues the same history finds the user's message in there.
            agentInput = if (core.historyId == historyId) "" else input
        }
        error("koog-compose: Handoff chain exceeded $maxAgents agents. Possible routing loop.")
    }

    private suspend fun handOffTo(agentName: String) {
        val target = session.findAgent(agentName)
            ?: error("koog-compose: Handoff target '$agentName' not registered.")

        val handoffTool = findHandoffTool(activeAgent, agentName)
        handoffTool?.onHandoff?.invoke(HandoffContext(session.stateStore))

        if (handoffTool?.continueHistory != false) {
            if (core.historyId == separateHistoryId(activeAgent)) core.historyId = sessionId
        } else {
            core.historyId = separateHistoryId(target)
            SessionStoreChatHistoryProvider(session.store, core.historyId).clearHistory()
        }

        activate(target)
        core.moveTo(target.initialPhaseName)
        core.show(AgentActivity.Thinking)
    }

    private fun activate(agent: KoogAgentDefinition) {
        activeAgent = agent
        _activeAgentName.value = agent.name
    }

    private fun restorePhase(vars: Map<String, String>, phaseName: String): String? {
        val agent = vars[ACTIVE_AGENT_VAR]?.let(session::findAgent) ?: session.mainAgent
        activate(agent)
        return agent.phaseRegistry.resolve(phaseName)?.name ?: agent.initialPhaseName
    }

    private fun executorFor(agent: KoogAgentDefinition): PromptExecutor =
        executors.getOrPut(agent.name) {
            RetryingPromptExecutor(
                delegate = testExecutor ?: session.contextFor(agent).createExecutor(),
                policy = session.config.retryPolicy,
            )
        }

    /** Where [agent] keeps its messages when it was handed off to without the conversation so far. */
    private fun separateHistoryId(agent: KoogAgentDefinition): String = "$sessionId:${agent.name}"

    private fun findHandoffTool(agent: KoogAgentDefinition, targetAgentName: String): HandoffTool? {
        val toolName = handoffToolName(targetAgentName)
        return (agent.toolRegistry.all + agent.phaseRegistry.all.flatMap { it.allTools() })
            .filterIsInstance<HandoffTool>()
            .firstOrNull { it.name == toolName }
    }

    /**
     * Finds the first agent (main or registered specialist) that owns [phaseName].
     */
    private fun resolveAgentForPhase(phaseName: String): KoogAgentDefinition? =
        (listOf(session.mainAgent) + session.agentRegistry.values)
            .firstOrNull { it.phaseRegistry.resolve(phaseName) != null }

    /**
     * One-shot structured extraction outside of any phase.
     *
     * ```kotlin
     * val sentiment = runner.extract<SentimentResult>(
     *     input = "I love this app but onboarding is confusing",
     *     instructions = "Extract sentiment as JSON."
     * )
     * ```
     */
    private suspend inline fun <reified T> extract(
        input: String,
        instructions: String,
        retries: Int = session.config.retryPolicy.structureFixingRetries,
        version: Int = 1,
        examples: List<T> = emptyList(),
        noinline validate: (T) -> io.github.koogcompose.phase.ValidationResult =
            { io.github.koogcompose.phase.ValidationResult.Valid },
    ): T {
        val context  = session.contextFor(session.mainAgent)
        val model    = resolveModel(context.providerConfig)
        val executor = buildExecutor(context.providerConfig)
        val output   = phaseOutput<T>(
            retries = retries,
            version = version,
            examples = examples,
            validate = validate,
        )

        val extractPrompt = prompt("koog-compose-extract") {
            if (instructions.isNotBlank()) system(instructions)
            user { +input }
        }

        return StructuredPhaseExecutor(executor, output, model)
            .executeStructured(extractPrompt)
    }

    private companion object {
        const val ACTIVE_AGENT_VAR = "koog-compose.active_agent"
        const val MAX_AGENTS_PER_TURN = 15
        val HANDOFF_PREFIX = handoffToolName("")
    }
}

private val KoogAgentDefinition.initialPhaseName: String
    get() = phaseRegistry.initialPhase?.name ?: ""
