package io.github.koogcompose.provider

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.http.client.KoogHttpClient
import ai.koog.prompt.Prompt
import ai.koog.prompt.executor.clients.anthropic.AnthropicClientSettings
import ai.koog.prompt.executor.clients.anthropic.AnthropicLLMClient
import ai.koog.prompt.executor.clients.openai.OpenAIClientSettings
import ai.koog.prompt.executor.clients.openai.OpenAILLMClient
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.streaming.StreamFrame
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlin.reflect.KClass

/**
 * Claude, with its thinking intact.
 *
 * Claude signs its thinking and wants it back unchanged when a tool has run. While streaming, koog
 * drops the signature, and then refuses to send the thinking without one. This puts it back.
 */
internal class ClaudeClient(
    private val settings: AnthropicClientSettings,
    httpClient: KoogHttpClient,
) : AnthropicLLMClient(settings, httpClient) {

    override suspend fun execute(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Message.Assistant =
        super.execute(prompt.withReasoning { it.encrypted != null }, model, tools)

    override fun executeStreaming(
        prompt: Prompt,
        model: LLModel,
        tools: List<ToolDescriptor>,
    ): Flow<StreamFrame> = flow {
        // By content block. A new one for every request, because several can run at the same time.
        val signatures = MutableStateFlow<Map<Int, String>>(emptyMap())
        val tap = StreamTap(httpClient) { event ->
            val delta = event["delta"] as? JsonObject
            val index = (event["index"] as? JsonPrimitive)?.intOrNull
            val signature = delta?.string("signature")
            if (index != null && signature != null) {
                signatures.update { it + (index to it[index].orEmpty() + signature) }
            }
        }
        AnthropicLLMClient(settings, tap)
            .executeStreaming(prompt.withReasoning { it.encrypted != null }, model, tools)
            .collect { frame ->
                emit(
                    if (frame is StreamFrame.ReasoningComplete && frame.encrypted == null) {
                        frame.copy(encrypted = signatures.value[frame.index])
                    } else {
                        frame
                    }
                )
            }
    }
}

/**
 * OpenAI and everything that speaks its language, such as DeepSeek.
 *
 * OpenAI keeps the reasoning to itself, so koog doesn't look for any in the stream. Others send it as
 * `reasoning_content` or `reasoning`. DeepSeek also wants it back when there are tools.
 */
internal class OpenAICompatibleClient(
    private val settings: OpenAIClientSettings,
    httpClient: KoogHttpClient,
) : OpenAILLMClient(settings, httpClient) {

    private val isOpenAI = settings.baseUrl.substringAfter("://").startsWith("api.openai.com")

    override suspend fun execute(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Message.Assistant =
        super.execute(prompt.forThisProvider(), model, tools)

    override fun executeStreaming(
        prompt: Prompt,
        model: LLModel,
        tools: List<ToolDescriptor>,
    ): Flow<StreamFrame> = channelFlow {
        val reasoning = MutableStateFlow("")
        val tap = StreamTap(httpClient) { event ->
            val choice = (event["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
            val delta = choice?.get("delta") as? JsonObject
            val text = delta?.string("reasoning_content") ?: delta?.string("reasoning")
            if (!text.isNullOrEmpty()) {
                reasoning.update { it + text }
                trySend(StreamFrame.ReasoningDelta(text = text))
            }
        }
        OpenAILLMClient(settings, tap).executeStreaming(prompt.forThisProvider(), model, tools).collect { frame ->
            // The reasoning comes before everything else, so the first other frame completes it.
            val complete = reasoning.value
            if (complete.isNotEmpty()) {
                reasoning.value = ""
                send(StreamFrame.ReasoningComplete(id = null, content = listOf(complete)))
            }
            send(frame)
        }
    }.buffer(Channel.UNLIMITED)

    private fun Prompt.forThisProvider() = withReasoning { !isOpenAI || it.encrypted != null }
}

/** Shows [onEvent] the events of a stream before koog reads them. */
private class StreamTap(
    private val delegate: KoogHttpClient,
    private val onEvent: (JsonObject) -> Unit,
) : KoogHttpClient by delegate {

    override fun <T : Any, R : Any, O : Any> sse(
        path: String,
        requestBody: T,
        requestBodyType: KClass<T>,
        dataFilter: (String?) -> Boolean,
        decodeStreamingResponse: (String) -> R,
        processStreamingChunk: (R) -> O?,
        parameters: Map<String, String>,
        headers: Map<String, String>,
    ): Flow<O> = delegate.sse(
        path = path,
        requestBody = requestBody,
        requestBodyType = requestBodyType,
        dataFilter = dataFilter,
        decodeStreamingResponse = { data ->
            data.toJsonOrNull()?.let(onEvent)
            decodeStreamingResponse(data)
        },
        processStreamingChunk = processStreamingChunk,
        parameters = parameters,
        headers = headers,
    )

    private fun String.toJsonOrNull(): JsonObject? = try {
        Json.parseToJsonElement(this) as? JsonObject
    } catch (_: SerializationException) {
        null
    }
}

private fun JsonObject.string(key: String): String? {
    val value: JsonElement? = this[key]
    return (value as? JsonPrimitive)?.contentOrNull
}

/** Only keeps the reasoning that the provider accepts. A message that consists of nothing else goes, too. */
private fun Prompt.withReasoning(isAccepted: (MessagePart.Reasoning) -> Boolean): Prompt = withMessages { messages ->
    messages.mapNotNull { message ->
        if (message !is Message.Assistant || message.parts.none { it is MessagePart.Reasoning }) return@mapNotNull message
        val parts = message.parts.filter { it !is MessagePart.Reasoning || isAccepted(it) }
        if (parts.all { it is MessagePart.Reasoning }) null else message.copy(parts = parts)
    }
}
