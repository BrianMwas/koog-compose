package io.github.koogcompose.phase

import ai.koog.agents.core.agent.entity.AIAgentGraphStrategy
import ai.koog.agents.core.agent.entity.AIAgentSubgraph
import ai.koog.agents.core.agent.session.AIAgentLLMWriteSession
import ai.koog.agents.core.dsl.builder.node
import ai.koog.agents.core.dsl.builder.strategy
import ai.koog.agents.core.dsl.builder.subgraph
import ai.koog.agents.core.dsl.extension.ChunkedHistoryCompressionStrategy
import ai.koog.agents.core.dsl.extension.Concept
import ai.koog.agents.core.dsl.extension.FactRetrievalHistoryCompressionStrategy
import ai.koog.agents.core.dsl.extension.FactType
import ai.koog.agents.core.dsl.extension.FromLastNMessagesHistoryCompressionStrategy
import ai.koog.agents.core.dsl.extension.HistoryCompressionStrategy
import ai.koog.agents.core.dsl.extension.ReceivedToolResults
import ai.koog.agents.core.dsl.extension.ToolCalls
import ai.koog.agents.core.dsl.extension.nodeExecuteTools
import ai.koog.agents.core.dsl.extension.nodeLLMCompressHistory
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.RequestMetaInfo
import ai.koog.utils.time.KoogClock
import io.github.koogcompose.provider.bindsThinkingToHistory
import io.github.koogcompose.session.CompressionTrigger
import io.github.koogcompose.session.ContextCondition
import io.github.koogcompose.session.HistoryCompression
import io.github.koogcompose.session.KoogComposeContext
import io.github.koogcompose.session.ResponseStreamer
import io.github.koogcompose.tool.ToolResult
import io.github.koogcompose.tool.toolResultOf

internal const val PHASE_SYSTEM_MARKER: String = "[koog-compose phase instructions]"

/**
 * Builds the koog graph that runs one turn: it starts in the active phase, follows transitions from
 * phase to phase, and finishes when the model replies without calling a tool.
 *
 * Each [PhaseScope] becomes one subgraph:
 *
 * ```
 * prompt → call LLM → finish                    (the reply has no tool calls)
 *             ↓ ↑
 *        execute tools → finish transition      (one of them was a transition)
 *                      → finish                 ([shouldStop])
 * ```
 *
 * @param streams Whether replies are requested as a stream of tokens or in one piece.
 * @param onModelCall Called before every request to the model, with the conversation so far.
 * @param shouldStop Checked after tools have run. When true, the run ends without another reply.
 * @param onPhaseTransition Called after a transition tool has run and before the next phase starts.
 */
internal class PhaseStrategyBuilder(
    private val context: KoogComposeContext<*>,
    private val scopes: Map<Phase, List<PhaseScope>>,
    private val tools: PhaseTools,
    private val streamer: ResponseStreamer,
    private val streams: Boolean,
    private val onModelCall: suspend (messages: List<Message>) -> Unit,
    private val shouldStop: () -> Boolean,
    private val onPhaseTransition: suspend (from: String, to: String, toolCallId: String?) -> Unit,
) {
    private val startPhaseName: String =
        context.activePhaseName ?: scopes.keys.first().name

    private var activePhaseName: String = startPhaseName
    private var nextPhaseName: String? = null

    /** True in a phase entered by a transition, where the user's message is already in the history. */
    private var continuesTurn = false
    private var sentMessages: List<Message> = emptyList()

    fun build(strategyName: String): AIAgentGraphStrategy<String, String> =
        strategy<String, String>(strategyName) {
            val router by node<String, String>("phase_router") { input ->
                continuesTurn = nextPhaseName != null
                activePhaseName = nextPhaseName ?: startPhaseName
                nextPhaseName = null
                input
            }
            edge(nodeStart forwardTo router)

            scopes.forEach { (phase, phaseScopes) ->
                val steps = phaseScopes.map { scopeSubgraph(it) }
                edge((router forwardTo steps.first()) onCondition { activePhaseName == phase.name })
                steps.forEachIndexed { index, step ->
                    edge((step forwardTo nodeFinish) onCondition { shouldStop() })
                    edge((step forwardTo router) onCondition { nextPhaseName != null })
                    edge((step forwardTo (steps.getOrNull(index + 1) ?: nodeFinish)) onCondition { nextPhaseName == null })
                }
            }
        }

    private fun StrategyBuilder.scopeSubgraph(scope: PhaseScope): AIAgentSubgraph<String, String> {
        val compression = context.config.historyCompression
        val compressAt = compression?.trigger?.messageCountOrNull

        val scopeSubgraph by subgraph<String, String>(name = scope.name, tools = tools.offeredIn(scope)) {
            val enterPhase by node<String, String>("${scope.name}_phase_prompt") { input ->
                tools.activate(scope)
                llm.writeSession { usePhaseInstructions(instructionsFor(scope)) }
                input
            }
            val callLLM by node<String, Message.Assistant>("${scope.name}_llm") { input ->
                llm.writeSession {
                    if (!continuesTurn && input.isNotBlank()) appendPrompt { user(input) }
                    continuesTurn = false
                    requestReply()
                }
            }
            val executeTools by nodeExecuteTools("${scope.name}_exec", parallel = scope.runsToolsInParallel)
            val compress by nodeLLMCompressHistory<ReceivedToolResults>(
                name = "${scope.name}_compress",
                strategy = compression?.strategy?.toKoogStrategy() ?: HistoryCompressionStrategy.NoCompression,
            )
            val sendToolResults by node<ReceivedToolResults, Message.Assistant>("${scope.name}_result") { results ->
                llm.writeSession {
                    appendToolResults(results)
                    requestReply()
                }
            }
            val finishTransition by node<ReceivedToolResults, String>("${scope.name}_transition_finish") { results ->
                llm.writeSession { appendToolResults(results) }
                val transition = checkNotNull(scope.transitionIn(results))
                nextPhaseName = transition.targetPhase
                val toolCallId = results.toolResults.first { it.tool == transition.toolName }.id
                onPhaseTransition(scope.phaseName, transition.targetPhase, toolCallId)
                ""
            }

            val stop by node<ReceivedToolResults, String>("${scope.name}_stop") { results ->
                llm.writeSession { appendToolResults(results) }
                ""
            }

            edge(nodeStart forwardTo enterPhase)
            edge(enterPhase forwardTo callLLM)

            // Models often write a line of text and call a tool in the same reply ("Let me check that"),
            // so only the absence of tool calls means that the reply is the final one.
            listOf(callLLM, sendToolResults).forEach { reply ->
                edge(
                    (reply forwardTo executeTools)
                        onCondition { it.toolCalls.isNotEmpty() }
                        transformed { ToolCalls(it.toolCalls) }
                )
                edge(
                    (reply forwardTo nodeFinish)
                        onCondition { it.toolCalls.isEmpty() }
                        transformed { it.textContent() }
                )
            }

            edge((executeTools forwardTo stop) onCondition { shouldStop() })
            edge((executeTools forwardTo finishTransition) onCondition { scope.transitionIn(it) != null })
            edge(
                (executeTools forwardTo compress) onCondition {
                    scope.transitionIn(it) == null && compressAt != null && llm.prompt.messages.size >= compressAt
                }
            )
            edge((executeTools forwardTo sendToolResults) onCondition { scope.transitionIn(it) == null })
            edge(compress forwardTo sendToolResults)
            edge(finishTransition forwardTo nodeFinish)
            edge(stop forwardTo nodeFinish)
        }
        return scopeSubgraph
    }

    /** The first transition among the tools that ran, unless it leads back to the same phase. */
    private fun PhaseScope.transitionIn(results: ReceivedToolResults): PhaseTransition? =
        results.toolResults
            .filter { toolResultOf(it.output) is ToolResult.Success }
            .firstNotNullOfOrNull { result ->
                transitions.firstOrNull { it.toolName == result.tool && it.targetPhase != phaseName }
            }

    private suspend fun AIAgentLLMWriteSession.requestReply(): Message.Assistant {
        dropInvalidThinking()
        onModelCall(prompt.messages)
        return if (streams) {
            streamer.collect(requestLLMStreaming()).also { reply ->
                if (reply.parts.isNotEmpty()) appendPrompt { message(reply) }
            }
        } else {
            requestLLM().also { streamer.publish(it) }
        }
    }

    /** Changing phases and compressing the history rewrite what the thinking in the history was based on. */
    private fun AIAgentLLMWriteSession.dropInvalidThinking() {
        val isUnchanged = prompt.messages.take(sentMessages.size) == sentMessages
        if (!isUnchanged && context.providerConfig.bindsThinkingToHistory) {
            rewritePrompt { current ->
                current.withMessages { messages -> messages.mapNotNull { it.withoutReasoning() } }
            }
        }
        sentMessages = prompt.messages
    }

    private fun AIAgentLLMWriteSession.appendToolResults(results: ReceivedToolResults) {
        appendPrompt {
            user { results.toolResults.forEach { toolResult(it.toMessagePart()) } }
        }
    }

    private fun AIAgentLLMWriteSession.usePhaseInstructions(instructions: String) {
        rewritePrompt { current ->
            current.withMessages { messages ->
                val system = Message.System(
                    "$PHASE_SYSTEM_MARKER\n$instructions",
                    RequestMetaInfo.create(KoogClock.System),
                )
                listOf(system) + messages.filterNot {
                    it is Message.System && it.textContent().startsWith(PHASE_SYSTEM_MARKER)
                }
            }
        }
    }

    private fun instructionsFor(scope: PhaseScope): String = buildList {
        add(context.promptStack.resolve().trim())
        add("CURRENT PHASE: ${scope.name}")
        addAll(scope.instructions())
        context.contextualInstructions.forEach { instruction ->
            val applies = when (val condition = instruction.condition) {
                is ContextCondition.Always -> true
                is ContextCondition.WhenPhase -> condition.phaseName == scope.phaseName || condition.phaseName == scope.name
                is ContextCondition.WhenBlocked -> false
            }
            if (applies) add(instruction.content.trim())
        }
    }.filter { it.isNotEmpty() }.joinToString(separator = "\n\n")
}

private val Message.Assistant.toolCalls: List<MessagePart.Tool.Call>
    get() = parts.filterIsInstance<MessagePart.Tool.Call>()

/** Null when there is nothing else in this message. */
private fun Message.withoutReasoning(): Message? {
    if (this !is Message.Assistant) return this
    val others = parts.filterNot { it is MessagePart.Reasoning }
    return if (others.isEmpty()) null else copy(parts = others)
}

// ── StrategyBuilder alias for extension functions ──────────────────────────────

/**
 * Alias for the Koog strategy builder DSL receiver type.
 * Gives us a place to hang extension functions for subgraph building.
 */
private typealias StrategyBuilder =
    ai.koog.agents.core.dsl.builder.AIAgentGraphStrategyBuilder<String, String>

// ── Compression mapping ────────────────────────────────────────────────────────

/**
 * Maps koog-compose's [HistoryCompression] sealed class to Koog's
 * [HistoryCompressionStrategy] types.
 */
private fun HistoryCompression.toKoogStrategy(): HistoryCompressionStrategy = when (this) {
    is HistoryCompression.WholeHistory ->
        HistoryCompressionStrategy.WholeHistory

    is HistoryCompression.FromLastN ->
        FromLastNMessagesHistoryCompressionStrategy(n)

    is HistoryCompression.Chunked ->
        ChunkedHistoryCompressionStrategy(chunkSize)

    is HistoryCompression.RetrieveFactsFromHistory ->
        FactRetrievalHistoryCompressionStrategy(
            concepts.map { concept ->
                Concept(
                    keyword = concept.keyword,
                    description = concept.description,
                    factType = concept.factType.toKoogFactType()
                )
            }
        )

}

private fun io.github.koogcompose.session.FactType.toKoogFactType(): FactType = when (this) {
    io.github.koogcompose.session.FactType.SINGLE -> FactType.SINGLE
    io.github.koogcompose.session.FactType.MULTIPLE -> FactType.MULTIPLE
}

/** The history size that triggers compression, or null when only phase changes do. */
private val CompressionTrigger.messageCountOrNull: Int?
    get() = when (this) {
        is CompressionTrigger.AfterMessages -> messageCount
        is CompressionTrigger.Both -> messageCount
        is CompressionTrigger.BetweenPhases -> null
    }
