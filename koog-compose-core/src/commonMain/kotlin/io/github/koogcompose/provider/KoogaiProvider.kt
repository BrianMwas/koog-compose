package io.github.koogcompose.provider

import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.http.client.ktor.KtorKoogHttpClient
import ai.koog.prompt.cache.memory.InMemoryPromptCache
import ai.koog.prompt.Prompt
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.cached.CachedPromptExecutor
import ai.koog.prompt.executor.clients.LLMClient
import ai.koog.prompt.executor.clients.LLMClientException
import ai.koog.prompt.executor.clients.anthropic.AnthropicClientSettings
import ai.koog.prompt.executor.clients.anthropic.AnthropicModels
import ai.koog.prompt.executor.clients.modelsById
import ai.koog.prompt.executor.clients.openai.OpenAIClientSettings
import ai.koog.prompt.executor.clients.openai.OpenAIModels
import ai.koog.prompt.executor.clients.openai.base.AbstractOpenAILLMClient
import ai.koog.prompt.executor.llms.MultiLLMPromptExecutor
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.executor.ollama.client.OllamaClient
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.AttachmentContent
import ai.koog.prompt.message.AttachmentSource
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.RequestMetaInfo
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.streaming.StreamFrame
import io.github.koogcompose.security.AuditLogger
import io.github.koogcompose.security.GuardedTool
import io.github.koogcompose.security.GuardrailEnforcer
import io.github.koogcompose.session.AIResponseChunk
import io.github.koogcompose.session.Attachment
import io.github.koogcompose.session.ChatMessage
import io.github.koogcompose.session.KoogComposeContext
import io.github.koogcompose.session.MessagePart as ChatMessagePart
import io.github.koogcompose.session.MessageRole
import io.github.koogcompose.session.toJsonObjectOrEmpty
import io.github.koogcompose.session.toMessagePart
import io.github.koogcompose.tool.SecureTool
import io.github.koogcompose.tool.toKoogTool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy
import ai.koog.utils.time.KoogClock

internal class KoogAIProvider<S>(
    private val context: KoogComposeContext<S>
) : AIProvider {
    private val enforcer: GuardrailEnforcer by lazy {
        GuardrailEnforcer(
            guardrails = context.config.guardrails,
            auditLogger = AuditLogger()
        )
    }

    // Wraps every SecureTool with the enforcer before use
    private fun List<SecureTool>.guarded(): List<SecureTool> =
        map { GuardedTool(it, enforcer) }

    private val executor: PromptExecutor by lazy {
        val base = buildExecutor(context.providerConfig)
        if (context.config.responseCache) {
            CachedPromptExecutor(
                cache = InMemoryPromptCache(maxEntries = null),
                nested = base
            )
        } else {
            base
        }
    }

    private var roundRobinIndex: Int = 0

    override fun <S> stream(
        context: KoogComposeContext<S>,
        history: List<ChatMessage>,
        systemPrompt: String,
        attachments: List<Attachment>
    ): Flow<AIResponseChunk> = flow {
        val koogTools = buildKoogToolRegistry(context.resolveEffectiveTools().guarded())
        val toolDescriptors = koogTools.tools.map { it.descriptor }
        val effectiveHistory = history.withPendingAttachments(attachments)
        val attempts = providerAttempts(context.providerConfig)
        var lastError: Throwable? = null

        for ((index, providerConfig) in attempts.withIndex()) {
            val prompt = buildPrompt(
                history = effectiveHistory,
                systemPrompt = systemPrompt,
                providerConfig = providerConfig
            )
            val model = resolveModel(providerConfig)
            var emittedAny = false

            try {
                executor.executeStreaming(prompt, model, toolDescriptors).collect { frame ->
                    val chunk = frame.toAIResponseChunk() ?: return@collect
                    emittedAny = true
                    emit(chunk)
                }
                return@flow
            } catch (error: CancellationException) {
                throw error
            } catch (error: LLMClientException) {
                // Provider-level failure (auth, rate-limit, bad request).
                // Always store as lastError; only retry if no tokens were
                // streamed yet and more attempts remain.
                lastError = error
                if (emittedAny || index == attempts.lastIndex) throw error
            } catch (error: Throwable) {
                lastError = error
                if (emittedAny || index == attempts.lastIndex) throw error
            }
        }

        throw lastError ?: IllegalStateException("No provider attempts were available")
    }

    /**
     * Resolves the [LLModel] for the current [KoogComposeContext].
     * Exposes internal resolution logic to the graph bridge.
     */
    internal fun resolveModelForConfig(): LLModel = resolveModel(context.providerConfig)

    private fun buildPrompt(
        history: List<ChatMessage>,
        systemPrompt: String,
        providerConfig: ProviderConfig
    ): Prompt {
        return prompt(
            id = "koog-compose",
            params = modelParams(
                settings = context.config.llmParams,
                provider = providerConfig,
                // The thinking before a tool call isn't part of this history.
                continuesWithoutThinking = history.lastOrNull()?.role == MessageRole.TOOL,
            )
        ) {
            if (systemPrompt.isNotBlank()) {
                system(systemPrompt)
            }
            messages(history.map(ChatMessage::toKoogMessage))
        }
    }

    private fun providerAttempts(config: ProviderConfig): List<ProviderConfig> = when (config) {
        is ProviderConfig.Router -> {
            if (config.providers.isEmpty()) {
                emptyList()
            } else {
                when (config.strategy) {
                    RouterStrategy.Fallback -> config.providers
                    RouterStrategy.RoundRobin -> {
                        val startIndex = roundRobinIndex % config.providers.size
                        roundRobinIndex = (roundRobinIndex + 1) % config.providers.size
                        config.providers.drop(startIndex) + config.providers.take(startIndex)
                    }
                }
            }
        }

        else -> listOf(config)
    }
}

/**
 * Creates a [PromptExecutor] for the given provider configuration.
 */
public fun buildExecutor(config: ProviderConfig): PromptExecutor {
    val base: PromptExecutor = when (config) {
        is ProviderConfig.Router -> MultiLLMPromptExecutor(
            config.providers.map(::buildClientForProvider)
        )

        else -> MultiLLMPromptExecutor(listOf(buildClientForProvider(config)))
    }
    return base
}

internal fun buildClientForProvider(config: ProviderConfig): LLMClient = when (config) {
    is ProviderConfig.OpenAI -> openAIClient(config)

    is ProviderConfig.Anthropic -> claudeClient(config)

    is ProviderConfig.Ollama -> OllamaClient(
        httpClientFactory = KtorKoogHttpClient.Factory(),
        baseUrl = config.baseUrl
    )
    is ProviderConfig.LiteRtLm -> error(
        "koog-compose: LiteRT-LM requires :koog-compose-mediapipe module. " +
            "Use LiteRtLmProvider directly instead of KoogAIProvider."
    )
    is ProviderConfig.OnDevice -> error(
        "koog-compose: OnDevice provider requires :koog-compose-mediapipe module. " +
            "The on-device model runs through OnDeviceProvider, not the standard " +
            "KoogAIProvider. Use koogCompose { provider { onDevice(...) } } and the " +
            "framework will route through OnDeviceProvider automatically."
    )
    is ProviderConfig.Router -> error("Nested routers are not supported")
}

private fun openAIClient(config: ProviderConfig.OpenAI): LLMClient {
    val settings = OpenAIClientSettings(baseUrl = normalizeOpenAIBaseUrl(config.baseUrl))
    val httpClient = AbstractOpenAILLMClient.createConfiguredHttpClient(
        apiKey = config.apiKey,
        settings = settings,
        httpClientFactory = KtorKoogHttpClient.Factory(),
        clientName = "OpenAI",
    )
    return OpenAICompatibleClient(settings, httpClient)
}

internal fun claudeClient(
    config: ProviderConfig.Anthropic,
    baseUrl: String = AnthropicClientSettings().baseUrl,
): LLMClient {
    val model = resolveModel(config)
    val settings = AnthropicClientSettings(
        // koog refuses models that came out after it did.
        modelVersionsMap = mapOf(model to model.id) + AnthropicClientSettings().modelVersionsMap,
        baseUrl = baseUrl,
    )
    val timeouts = settings.timeoutConfig
    val httpClient = KtorKoogHttpClient.Factory().create(
        clientName = "Anthropic",
        baseUrl = settings.baseUrl,
        headers = mapOf("x-api-key" to config.apiKey, "anthropic-version" to settings.apiVersion),
        requestTimeoutMillis = timeouts.requestTimeoutMillis,
        connectTimeoutMillis = timeouts.connectTimeoutMillis,
        socketTimeoutMillis = timeouts.socketTimeoutMillis,
        json = Json {
            ignoreUnknownKeys = true
            explicitNulls = false
            namingStrategy = JsonNamingStrategy.SnakeCase
        },
    )
    return ClaudeClient(settings, httpClient)
}

internal fun normalizeOpenAIBaseUrl(baseUrl: String): String =
    baseUrl.removeSuffix("/").removeSuffix("/v1")

internal fun resolveModel(config: ProviderConfig): LLModel = when (config) {
    is ProviderConfig.OpenAI ->
        OpenAIModels.modelsById()[config.model]
            ?: config.model.asCustomModel(OpenAIModels.Chat.GPT4o)

    is ProviderConfig.Anthropic ->
        AnthropicModels.modelsById()[config.model]
            ?: config.model.asCustomModel(AnthropicModels.Sonnet_4_5)

    is ProviderConfig.Ollama -> LLModel(
        provider = LLMProvider.Ollama,
        id = config.model,
        capabilities = listOf(
            LLMCapability.Completion,
            LLMCapability.Temperature,
            LLMCapability.Tools,
            LLMCapability.Schema.JSON.Basic
        )
    )

    is ProviderConfig.LiteRtLm -> LLModel(
        provider = LLMProvider.Ollama, // reuse Ollama provider type as placeholder
        id = "litertlm-gemma3",
        capabilities = listOf(
            LLMCapability.Completion,
            LLMCapability.Tools,
        )
    )

    is ProviderConfig.OnDevice -> LLModel(
        provider = LLMProvider.Ollama,
        id = "on-device-gemma4",
        capabilities = listOf(
            LLMCapability.Completion,
            LLMCapability.Tools,
        )
    )

    is ProviderConfig.Router ->
        resolveModel(config.providers.first())
}

internal fun buildKoogToolRegistry(tools: List<SecureTool>): ToolRegistry {
    if (tools.isEmpty()) return ToolRegistry.EMPTY
    val koogTools = tools.map { it.toKoogTool() }
    return ToolRegistry {
        koogTools.forEach { koogTool -> tool(koogTool) }
    }
}

private fun ChatMessage.toKoogMessage(): Message = when (role) {
    MessageRole.USER -> {
        val parts = buildList<MessagePart.RequestPart> {
            if (textContent.isNotBlank()) {
                add(MessagePart.Text(textContent))
            }
            addAll(attachments.map(Attachment::toKoogContentPart))
        }
        Message.User(parts, RequestMetaInfo.create(KoogClock.System))
    }

    MessageRole.ASSISTANT ->
        Message.Assistant(textContent, ResponseMetaInfo.create(KoogClock.System))

    MessageRole.SYSTEM ->
        Message.System(textContent, RequestMetaInfo.create(KoogClock.System))

    // koog 1.0.0: tool calls/results are MessagePart.Tool.* carried inside an
    // assistant (call) or user (result) message, not standalone Message.Tool types.
    MessageRole.TOOL -> when (val part = parts.firstOrNull()) {
        is ChatMessagePart.ToolCall -> Message.Assistant(
            MessagePart.Tool.Call(
                id = part.id,
                tool = part.toolName,
                args = part.args.toString(),
            ),
            metaInfo = ResponseMetaInfo.create(KoogClock.System),
        )

        is ChatMessagePart.ToolResult -> Message.User(
            MessagePart.Tool.Result(
                id = part.id,
                tool = part.toolName,
                output = part.result,
            ),
            metaInfo = RequestMetaInfo.create(KoogClock.System),
        )

        else -> error("koog-compose: The tool message '$id' has neither a call nor a result.")
    }
}

internal fun Attachment.toKoogContentPart(): MessagePart.Attachment = when (this) {
    is Attachment.Image -> MessagePart.Attachment(
        AttachmentSource.Image(
            content = AttachmentContent.URL(uri),
            format = uri.inferFormat("png"),
            fileName = uri.inferFormat("png"),
        )
    )

    is Attachment.Document -> MessagePart.Attachment(
        AttachmentSource.File(
            content = AttachmentContent.URL(uri),
            format = mimeType.substringAfterLast('/', missingDelimiterValue = uri.inferFormat("txt")),
            mimeType = mimeType,
            fileName = uri.inferFormat("txt"),
        )
    )

    is Attachment.Audio -> MessagePart.Attachment(
        AttachmentSource.Audio(
            content = AttachmentContent.URL(uri),
            format = uri.inferFormat("mp3"),
            fileName = uri.inferFormat("mp3"),
        )
    )
}

private fun List<ChatMessage>.withPendingAttachments(attachments: List<Attachment>): List<ChatMessage> {
    if (attachments.isEmpty()) return this
    val lastUserIndex = indexOfLast { it.role == MessageRole.USER }
    if (lastUserIndex == -1) return this

    return mapIndexed { index, message ->
        if (index == lastUserIndex) {
            message.copy(parts = message.parts + attachments.map(Attachment::toMessagePart))
        } else {
            message
        }
    }
}

internal fun StreamFrame.toAIResponseChunk(): AIResponseChunk? = when (this) {
    is StreamFrame.TextDelta -> AIResponseChunk.TextDelta(text)
    is StreamFrame.TextComplete -> AIResponseChunk.TextComplete(text)
    is StreamFrame.ReasoningDelta -> (text ?: summary)?.let(AIResponseChunk::ReasoningDelta)
    is StreamFrame.ToolCallComplete -> AIResponseChunk.ToolCallRequest(
        toolCallId = id,
        toolName = name,
        args = content.toJsonObjectOrEmpty()
    )

    is StreamFrame.End -> AIResponseChunk.End
    else -> null
}

private fun String.asCustomModel(fallback: LLModel): LLModel = LLModel(
    provider = fallback.provider,
    id = this,
    capabilities = fallback.capabilities,
    contextLength = fallback.contextLength,
    maxOutputTokens = fallback.maxOutputTokens
)

/**
 * Resolved default generation parameters for a [ProviderConfig], used to fill
 * in [LLMParams] when the caller hasn't supplied explicit `llmParams`.
 */
internal data class GenerationDefaults(val temperature: Double?, val maxTokens: Int?)

internal fun ProviderConfig.generationDefaults(): GenerationDefaults = when (this) {
    is ProviderConfig.Anthropic -> GenerationDefaults(temperature, maxTokens)
    is ProviderConfig.Ollama -> GenerationDefaults(temperature, maxTokens)
    is ProviderConfig.OpenAI -> GenerationDefaults(temperature, maxTokens)
    is ProviderConfig.LiteRtLm -> GenerationDefaults(temperature = null, maxTokens = maxTokens)
    is ProviderConfig.OnDevice -> GenerationDefaults(temperature = null, maxTokens = null)
    is ProviderConfig.Router -> providers.firstOrNull()?.generationDefaults()
        ?: GenerationDefaults(temperature = null, maxTokens = null)
}

private fun String.inferFormat(defaultFormat: String): String {
    val sanitized = substringBefore('?').substringBefore('#')
    val extension = sanitized.substringAfterLast('.', missingDelimiterValue = "")
    return extension.takeIf { it.isNotBlank() } ?: defaultFormat
}
