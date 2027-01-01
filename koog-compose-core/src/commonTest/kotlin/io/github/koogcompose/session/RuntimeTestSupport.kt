package io.github.koogcompose.session

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.prompt.Prompt
import ai.koog.prompt.dsl.ModerationResult
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.streaming.StreamFrame
import ai.koog.utils.time.KoogClock
import io.github.koogcompose.event.EventHandlers
import io.github.koogcompose.event.KoogEvent
import io.github.koogcompose.phase.PhaseRegistry
import io.github.koogcompose.security.PendingConfirmation
import io.github.koogcompose.tool.PermissionLevel
import io.github.koogcompose.tool.SecureTool
import io.github.koogcompose.tool.ToolResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Turns run on real threads, so a turn that hangs has to be stopped by the clock. */
internal val TURN_TIMEOUT = 20.seconds

@Serializable
internal data class Counter(val count: Int = 0)

/** One request to the model. */
internal class Request(val index: Int, val prompt: Prompt, val tools: List<String>) {
    val instructions: String =
        prompt.messages.filterIsInstance<Message.System>().joinToString("\n") { it.textContent() }
    val phase: String? = Regex("CURRENT PHASE: (\\S+)").find(instructions)?.groupValues?.get(1)

    /** What tools returned since the last reply. Empty when the request starts with the user's message. */
    val toolResults: List<String> =
        prompt.messages.last().parts.filterIsInstance<MessagePart.Tool.Result>().map { it.output }

    /** What the user wrote. koog also puts tool calls in here as text, once their phase is over. */
    val userTexts: List<String> =
        prompt.messages.filterIsInstance<Message.User>()
            .flatMap { it.parts.filterIsInstance<MessagePart.Text>() }
            .map { it.text }
            .filterNot { it.startsWith("{\"tool_call_id\"") }
}

/**
 * Plays the model: [reply] answers every request.
 *
 * Streams the way the cloud providers do, with text and tool arguments split into small pieces.
 */
internal class ScriptedModel(
    private val finishReason: String? = null,
    private val reply: suspend (Request) -> List<MessagePart.ResponsePart>,
) : PromptExecutor() {

    private val _requests = MutableStateFlow<List<Request>>(emptyList())
    val requests: List<Request> get() = _requests.value

    private suspend fun answer(prompt: Prompt, tools: List<ToolDescriptor>): List<MessagePart.ResponsePart> {
        val request = Request(_requests.value.size, prompt, tools.map { it.name })
        _requests.update { it + request }
        return reply(request)
    }

    override suspend fun execute(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Message.Assistant =
        Message.Assistant(answer(prompt, tools), usage(), finishReason)

    /** Every request costs the same. */
    private fun usage() = ResponseMetaInfo.create(KoogClock.System, inputTokensCount = 100, outputTokensCount = 10)

    override fun executeStreaming(
        prompt: Prompt,
        model: LLModel,
        tools: List<ToolDescriptor>,
    ): Flow<StreamFrame> = flow {
        answer(prompt, tools).forEachIndexed { index, part ->
            when (part) {
                is MessagePart.Text -> {
                    part.text.chunked(3).forEach { emit(StreamFrame.TextDelta(it, index)) }
                    emit(StreamFrame.TextComplete(part.text, index))
                }
                is MessagePart.Tool.Call -> {
                    emit(StreamFrame.ToolCallDelta(part.id, part.tool, null, index))
                    part.args.chunked(5).forEach { emit(StreamFrame.ToolCallDelta(null, null, it, index)) }
                    emit(StreamFrame.ToolCallComplete(part.id, part.tool, part.args, index))
                }
                is MessagePart.Reasoning -> {
                    part.content.forEach { text ->
                        text.chunked(4).forEach { emit(StreamFrame.ReasoningDelta(text = it, index = index)) }
                    }
                    emit(StreamFrame.ReasoningComplete(part.id, part.content, part.summary, part.encrypted, index))
                }
                else -> Unit
            }
        }
        emit(StreamFrame.End(finishReason, usage()))
    }

    override suspend fun moderate(prompt: Prompt, model: LLModel) = ModerationResult(false, emptyMap())

    override fun close() = Unit
}

internal fun say(text: String): List<MessagePart.ResponsePart> = listOf(MessagePart.Text(text))

internal fun think(text: String): List<MessagePart.ResponsePart> = listOf(MessagePart.Reasoning(listOf(text)))

internal fun call(vararg tools: String): List<MessagePart.ResponsePart> =
    tools.mapIndexed { index, tool -> MessagePart.Tool.Call(id = "call-$index-$tool", tool = tool, args = "{}") }

internal class TestTool(
    override val name: String,
    override val permissionLevel: PermissionLevel = PermissionLevel.SAFE,
    override val cacheTtl: Duration? = null,
    private val onRun: suspend () -> Unit = {},
) : SecureTool {
    private val _runs = MutableStateFlow(0)
    val runs: Int get() = _runs.value

    override val description = "Does $name"

    override suspend fun execute(args: JsonObject): ToolResult {
        _runs.update { it + 1 }
        onRun()
        return ToolResult.Success("$name done")
    }
}

/** Records everything an app would get to see in its event handlers. */
internal class RecordedEvents {
    private val events = MutableStateFlow<List<KoogEvent>>(emptyList())
    val handlers = EventHandlers { onEvent { event -> events.update { it + event } } }

    val all: List<KoogEvent> get() = events.value
    inline fun <reified T : KoogEvent> of(): List<T> = events.value.filterIsInstance<T>()
}

@Suppress("UNCHECKED_CAST")
internal fun testContext(
    globalTools: List<SecureTool> = emptyList(),
    config: KoogConfig.Builder.() -> Unit = {},
    state: UnifiedAgentBuilder<Counter>.() -> Unit = { initialState(Counter.serializer()) { Counter() } },
    phases: PhaseRegistry.Builder.() -> Unit,
): KoogComposeContext<Counter> = koogCompose<Counter> {
    provider { ollama(model = "test") }
    state()
    if (globalTools.isNotEmpty()) tools { globalTools.forEach { register(it) } }
    phases(phases)
    config {
        retry { initialDelayMs = 1 }
        config()
    }
} as KoogComposeContext<Counter>

/** Runs [start] and waits until the turn it started is over. */
internal suspend fun PhaseSession<*>.turn(start: PhaseSession<*>.() -> Unit) {
    val turn = turnId.value + 1
    start()
    awaitTurn(turn)
}

internal suspend fun PhaseSession<*>.awaitTurn(turn: Int) {
    turnId.first { it >= turn }
    activity.first { it.isOver }
}

internal suspend fun SessionRunner<*>.turn(start: SessionRunner<*>.() -> Unit) {
    val turn = turnId.value + 1
    start()
    turnId.first { it >= turn }
    activity.first { it.isOver }
}

internal suspend fun KoogSessionHandle.awaitConfirmation(): PendingConfirmation =
    permissionManager!!.pendingConfirmation.first { it != null }!!

private val AgentActivity.isOver: Boolean
    get() = this is AgentActivity.Completed || this is AgentActivity.Failed || this is AgentActivity.Blocked
