package io.github.koogcompose.phase

import ai.koog.agents.chatMemory.feature.ChatHistoryProvider
import ai.koog.agents.chatMemory.feature.ChatMemory
import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.agent.config.MissingToolsConversionStrategy
import ai.koog.agents.core.agent.config.ToolCallDescriber
import ai.koog.agents.features.eventHandler.feature.EventHandler
import ai.koog.agents.snapshot.feature.Persistence
import ai.koog.agents.snapshot.providers.file.FilePersistenceStorageProvider
import ai.koog.agents.snapshot.providers.filters.AgentCheckpointPredicateFilter
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.message.Message
import ai.koog.serialization.kotlinx.KotlinxSerializer
import io.github.koogcompose.event.EventHandlers
import io.github.koogcompose.event.KoogEvent
import io.github.koogcompose.event.confirmationRequested
import io.github.koogcompose.event.installKoogEventHandlers
import io.github.koogcompose.layout.LayoutDirectiveProcessor
import io.github.koogcompose.provider.modelParams
import io.github.koogcompose.provider.resolveModel
import io.github.koogcompose.security.AuditLogger
import io.github.koogcompose.security.GuardedTool
import io.github.koogcompose.security.GuardrailEnforcer
import io.github.koogcompose.security.PermissionManager
import io.github.koogcompose.session.CompressionTrigger
import io.github.koogcompose.session.KoogComposeContext
import io.github.koogcompose.session.ResponseStreamer
import io.github.koogcompose.session.SessionStore
import io.github.koogcompose.session.SessionStoreChatHistoryProvider
import io.github.koogcompose.tool.SecureTool
import io.github.koogcompose.workflow.EmitLayoutDirectiveSecureTool
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.io.files.Path
import kotlin.time.Clock

/**
 * Creates the koog [AIAgent] that runs the turns of a phase-based conversation.
 *
 * The strategy is the graph built by [PhaseStrategyBuilder]. Three koog features are installed:
 *
 * 1. **[ChatMemory]** — owns the conversation history. Loads it before each run and saves it after,
 *    through the caller's [SessionStore].
 *
 * 2. **Koog [EventHandler]** via [installKoogEventHandlers] — maps Koog's lifecycle callbacks (tool
 *    calls, agent completion, failures) to koog-compose's [KoogEvent] hierarchy.
 *
 * 3. **[Persistence]** — captures complete agent state (message history, current
 *    node, input data, timestamps) at each execution point. Supports rollback to
 *    previous checkpoints via Koog's snapshot API.
 *    **Disabled by default** — pass `persistenceStorage` to opt-in for crash recovery.
 *    All data stays on the user's device.
 *
 * Call `agent.run(userMessage, sessionId)`. Every run starts in the context's active phase: to
 * continue in the phase the last run ended in, create the next agent with
 * [KoogComposeContext.withPhase]. [io.github.koogcompose.session.PhaseSession] does this for you.
 */
public object PhaseAwareAgent {

    /** @param coroutineScope No longer used: events are dispatched in order, while the agent runs. */
    @Suppress("UNUSED_PARAMETER")
    public fun <S> create(
        context: KoogComposeContext<S>,
        promptExecutor: PromptExecutor,
        sessionId: String,
        store: SessionStore,
        strategyName: String = "koog-compose-phases",
        tokenSink: MutableSharedFlow<String>? = null,
        eventHandlers: EventHandlers = EventHandlers.Empty,
        currentTurnId: () -> String = { "0" },
        coroutineScope: CoroutineScope = CoroutineScope(Dispatchers.Default),
        persistenceStorage: FilePersistenceStorageProvider<Path>? = null,
        permissionManager: PermissionManager? = null,
        layoutProcessor: LayoutDirectiveProcessor? = null,
    ): AIAgent<String, String> {
        val enforcer = GuardrailEnforcer(context.config.guardrails, AuditLogger())
        if (permissionManager != null) {
            enforcer.onConfirmationRequired = { tool, args ->
                permissionManager.confirm(tool, args) {
                    eventHandlers.dispatch(confirmationRequested(tool, args, currentTurnId(), context.activePhaseName))
                }
            }
        }

        return build(
            context = context,
            promptExecutor = promptExecutor,
            historyProvider = SessionStoreChatHistoryProvider(store, sessionId),
            strategyName = strategyName,
            streamer = ResponseStreamer(tokenSink, layoutProcessor),
            streams = context.config.streamingEnabled && tokenSink != null,
            eventHandlers = eventHandlers,
            currentTurnId = currentTurnId,
            layoutProcessor = layoutProcessor,
            persistenceStorage = persistenceStorage,
            guard = { GuardedTool(it, enforcer, sessionId = sessionId, eventSink = context.config.eventSink) },
        )
    }

    /**
     * @param onModelCall Called before every request to the model, with the conversation so far.
     * @param shouldStop Checked after tools have run. When true, the run ends without another reply.
     * @param guard Wraps every tool with the checks it has to pass before it runs.
     */
    internal fun build(
        context: KoogComposeContext<*>,
        promptExecutor: PromptExecutor,
        historyProvider: ChatHistoryProvider,
        strategyName: String,
        streamer: ResponseStreamer,
        streams: Boolean,
        eventHandlers: EventHandlers,
        currentTurnId: () -> String,
        layoutProcessor: LayoutDirectiveProcessor?,
        persistenceStorage: FilePersistenceStorageProvider<Path>? = null,
        onModelCall: suspend (messages: List<Message>) -> Unit = {},
        shouldStop: () -> Boolean = { false },
        guard: (SecureTool) -> SecureTool,
    ): AIAgent<String, String> {
        val phases = context.phaseRegistry.resolveToolRefs(context.toolRegistry)
        val initialPhase = phases.initialPhase
            ?: error("koog-compose: No phases registered. Add at least one phase { } block.")
        var phaseName = context.activePhaseName ?: initialPhase.name
        requireNotNull(phases.resolve(phaseName)) { "koog-compose: Phase '$phaseName' not found in registry." }

        // When a layout { } block is configured, let the agent drive the UI by calling
        // emit_layout_directive — bridged to the session's layout processor.
        val globalTools = context.toolRegistry.all +
            listOfNotNull(layoutProcessor?.let(::EmitLayoutDirectiveSecureTool))
        val scopes = phases.all.associateWith { it.toScopes(globalTools) }
        val tools = PhaseTools(scopes.values.flatten(), guard)

        val strategy = PhaseStrategyBuilder(
            context = context.copy(phaseRegistry = phases, activePhaseName = phaseName),
            scopes = scopes,
            tools = tools,
            streamer = streamer,
            streams = streams,
            onModelCall = onModelCall,
            shouldStop = shouldStop,
            onPhaseTransition = { from, to, toolCallId ->
                phaseName = to
                eventHandlers.dispatch(
                    KoogEvent.PhaseTransitioned(
                        timestampMs = Clock.System.now().toEpochMilliseconds(),
                        turnId = currentTurnId(),
                        phaseName = from,
                        toolCallId = toolCallId,
                        fromPhaseName = from,
                        toPhaseName = to,
                    )
                )
            },
        ).build(strategyName)

        val agentConfig = AIAgentConfig(
            // The strategy adds the instructions when it enters a phase.
            prompt = prompt("koog-compose-session", modelParams(context.config.llmParams, context.providerConfig)) { },
            model = resolveModel(context.providerConfig),
            maxAgentIterations = context.config.maxAgentIterations,
            missingToolsConversionStrategy = MissingToolsConversionStrategy.Missing(
                ToolCallDescriber.JSON
            ),
            serializer = KotlinxSerializer()
        )

        // AfterMessages(n) → window of n messages.
        val historyWindow: Int? = when (val trigger = context.config.historyCompression?.trigger) {
            is CompressionTrigger.AfterMessages -> trigger.messageCount
            is CompressionTrigger.Both -> trigger.messageCount
            else -> null
        }

        return AIAgent(
            promptExecutor = promptExecutor,
            agentConfig = agentConfig,
            strategy = strategy,
            toolRegistry = tools.registry,
            installFeatures = {
                install(ChatMemory) {
                    chatHistoryProvider = historyProvider
                    if (historyWindow != null) windowSize(historyWindow)
                }

                if (eventHandlers !== EventHandlers.Empty) {
                    install(EventHandler) {
                        installKoogEventHandlers(
                            eventHandlers = eventHandlers,
                            phaseName = { phaseName },
                            turnIdProvider = currentTurnId,
                        )
                    }
                }

                if (persistenceStorage != null) {
                    install(Persistence) {
                        storage = persistenceStorage
                        enableAutomaticPersistence = true
                    }
                }
            }
        )
    }

    /**
     * Enable file-based persistence for crash recovery.
     *
     * Pass a fully-constructed [FilePersistenceStorageProvider] to persist
     * agent checkpoints to disk. All data stays on the user's device.
     *
     * ```kotlin
     * PhaseAwareAgent.create(
     *     context = ctx,
     *     promptExecutor = executor,
     *     sessionId = "session-1",
     *     store = store,
     *     persistenceStorage = myFilePersistenceProvider,  // opt-in
     * )
     * ```
     */
    public fun withPersistence(
        provider: FilePersistenceStorageProvider<AgentCheckpointPredicateFilter>,
    ): PhaseAwareAgentCreateConfig =
        PhaseAwareAgentCreateConfig(persistenceStorage = provider)
}

/**
 * Configuration object for [PhaseAwareAgent.create].
 * Returned by [PhaseAwareAgent.withPersistence] for fluent chaining.
 */
public class PhaseAwareAgentCreateConfig internal constructor(
    internal val persistenceStorage: FilePersistenceStorageProvider<AgentCheckpointPredicateFilter>? = null
)
