package io.github.koogcompose.provider

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.prompt.Prompt
import ai.koog.prompt.dsl.ModerationResult
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.streaming.StreamFrame
import io.github.koogcompose.session.RetryPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Retries failed model calls according to [policy].
 *
 * It retries the one call that failed, not the whole turn: running the turn again would also run
 * the tools that had already succeeded, such as a payment, a second time.
 */
internal class RetryingPromptExecutor(
    private val delegate: PromptExecutor,
    private val policy: RetryPolicy,
) : PromptExecutor() {

    override suspend fun execute(
        prompt: Prompt,
        model: LLModel,
        tools: List<ToolDescriptor>,
    ): Message.Assistant = retrying { delegate.execute(prompt, model, tools) }

    override fun executeStreaming(
        prompt: Prompt,
        model: LLModel,
        tools: List<ToolDescriptor>,
    ): Flow<StreamFrame> = flow {
        // Once a frame is out the user may have seen it, so starting over would repeat it.
        var hasEmitted = false
        retrying(canRetry = { !hasEmitted }) {
            delegate.executeStreaming(prompt, model, tools).collect { frame ->
                hasEmitted = true
                emit(frame)
            }
        }
    }

    override suspend fun executeMultipleChoices(
        prompt: Prompt,
        model: LLModel,
        tools: List<ToolDescriptor>,
    ) = retrying { delegate.executeMultipleChoices(prompt, model, tools) }

    override suspend fun moderate(prompt: Prompt, model: LLModel): ModerationResult =
        retrying { delegate.moderate(prompt, model) }

    override suspend fun models() = delegate.models()

    override fun getStandardJsonSchemaGenerator(model: LLModel) = delegate.getStandardJsonSchemaGenerator(model)

    override fun getBasicJsonSchemaGenerator(model: LLModel) = delegate.getBasicJsonSchemaGenerator(model)

    override fun close(): Unit = delegate.close()

    private suspend fun <T> retrying(canRetry: () -> Boolean = { true }, call: suspend () -> T): T {
        var delayMs = policy.initialDelayMs
        repeat(policy.maxAttempts - 1) {
            try {
                return call()
            } catch (e: Throwable) {
                // Stop if this turn was cancelled. A provider's own timeout is also a
                // CancellationException, but leaves this coroutine active and is worth a retry.
                if (e is CancellationException) currentCoroutineContext().ensureActive()
                if (!canRetry()) throw e
            }
            delay(delayMs)
            delayMs = (delayMs * policy.backoffMultiplier).toLong()
        }
        return call()
    }
}
