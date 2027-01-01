package io.github.koogcompose.provider

import ai.koog.prompt.executor.clients.anthropic.AnthropicParams
import ai.koog.prompt.executor.clients.anthropic.models.AnthropicThinking
import ai.koog.prompt.executor.ollama.client.OllamaParams
import ai.koog.prompt.params.LLMParams
import io.github.koogcompose.session.LLMParamsConfig
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * What every request to the model is sent with: [settings] from the `llmParams { }` block, and where
 * those are null, what was configured for the [provider].
 *
 * @param continuesWithoutThinking The request continues a turn whose thinking wasn't kept. Claude up to
 *   4.5 only accepts that when thinking is off.
 */
internal fun modelParams(
    settings: LLMParamsConfig?,
    provider: ProviderConfig,
    continuesWithoutThinking: Boolean = false,
): LLMParams {
    val defaults = provider.generationDefaults()
    val temperature = settings?.temperature ?: defaults.temperature
    val maxTokens = settings?.maxTokens ?: defaults.maxTokens
    val stopSequences = settings?.stopSequences?.ifEmpty { null }

    return when (provider) {
        is ProviderConfig.Router ->
            modelParams(settings, provider.providers.first(), continuesWithoutThinking)

        is ProviderConfig.Anthropic -> {
            val needsBudget = needsThinkingBudget(provider.model)
            val budget = provider.thinkingBudget.takeIf { provider.thinking && needsBudget && !continuesWithoutThinking }
            require(budget == null || maxTokens == null || budget < maxTokens) {
                "koog-compose: maxTokens ($maxTokens) includes the thinking, so it has to be higher than " +
                    "thinkingBudget ($budget)."
            }
            AnthropicParams(
                temperature = temperature,
                maxTokens = maxTokens ?: when {
                    budget != null -> budget + DEFAULT_REPLY_TOKENS
                    needsBudget -> null
                    // These models may think without being asked to, which counts towards the limit.
                    else -> DEFAULT_REPLY_TOKENS + DEFAULT_THINKING_TOKENS
                },
                topP = settings?.topP,
                topK = settings?.topK,
                stopSequences = stopSequences,
                thinking = budget?.let { AnthropicThinking.Enabled(it) },
                // koog doesn't know this kind of thinking yet.
                additionalProperties = if (provider.thinking && !needsBudget) {
                    mapOf("thinking" to buildJsonObject {
                        put("type", "adaptive")
                        put("display", "summarized")
                    })
                } else {
                    null
                },
            )
        }

        is ProviderConfig.Ollama -> OllamaParams(
            temperature = temperature,
            maxTokens = maxTokens,
            think = provider.thinking,
        )

        is ProviderConfig.OpenAI, is ProviderConfig.LiteRtLm, is ProviderConfig.OnDevice -> LLMParams(
            temperature = temperature,
            maxTokens = maxTokens,
            additionalProperties = buildMap<String, JsonElement> {
                settings?.topP?.let { put("top_p", JsonPrimitive(it)) }
                settings?.topK?.let { put("top_k", JsonPrimitive(it)) }
                stopSequences?.let { put("stop", JsonArray(it.map(::JsonPrimitive))) }
            }.ifEmpty { null },
        )
    }
}

private const val DEFAULT_REPLY_TOKENS = 4_096
private const val DEFAULT_THINKING_TOKENS = 12_000

/**
 * Whether [model] has to be told how many tokens it may think for. Claude does up to version 4.5. Later
 * ones decide for themselves, and reject a budget.
 */
internal fun needsThinkingBudget(model: String): Boolean = BUDGET_MODELS.containsMatchIn(model)

private val BUDGET_MODELS = Regex("^claude-([23]|instant|(opus|sonnet|haiku)-4(-[0-5])?(-\\d{8}|-latest)?$)")

/**
 * Whether the thinking of this model is only valid as long as the messages before it stay the same.
 * Later versions of Claude reject it otherwise.
 */
internal val ProviderConfig.bindsThinkingToHistory: Boolean
    get() = when (this) {
        is ProviderConfig.Anthropic -> !needsThinkingBudget(model)
        is ProviderConfig.Router -> providers.any { it.bindsThinkingToHistory }
        else -> false
    }
