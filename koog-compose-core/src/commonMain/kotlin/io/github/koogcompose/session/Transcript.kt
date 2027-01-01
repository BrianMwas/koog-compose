package io.github.koogcompose.session

import ai.koog.prompt.message.Message
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The conversation as the user sees it, including messages that wait for their turn and the reply
 * that is being written.
 *
 * The model's history is kept apart from this. It can be cut or compressed, and it has no reasoning.
 */
internal class Transcript {
    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    private val _inProgress = MutableStateFlow<ChatMessage?>(null)
    val inProgress: StateFlow<ChatMessage?> = _inProgress.asStateFlow()

    /** Tools can run in parallel, and each one adds its result. */
    private val lock = Mutex()

    /** What the model's history holds of the reply, so what remains of it when the turn is cancelled. */
    private var keptParts = emptyList<MessagePart>()

    /** The model that is asked next, for providers that don't report which one replied. */
    var modelId: String? = null
    private var model: String? = null
    private var inputTokens: Int? = null
    private var outputTokens: Int? = null
    private var isCutOff = false

    /** Adds a user message that waits for its turn, and returns its ID. */
    fun enqueue(text: String): String {
        val message = ChatMessage(randomId(), MessageRole.USER, messageParts(text), state = MessageState.SENDING)
        _messages.update { it + message }
        return message.id
    }

    /** Marks a message whose turn never started. */
    fun drop(messageId: String) = change(messageId) {
        if (it.state == MessageState.SENDING) it.copy(state = MessageState.ERROR) else it
    }

    /** Starts the reply to [messageId], or to nobody when the app started the turn. Returns the ID of the reply. */
    fun begin(messageId: String?): String {
        keptParts = emptyList()
        model = null
        inputTokens = null
        outputTokens = null
        isCutOff = false
        val reply = ChatMessage(randomId(), MessageRole.ASSISTANT, emptyList(), state = MessageState.STREAMING)
        _messages.update { list ->
            val question = list.indexOfFirst { it.id == messageId }
            val firstWaiting = list.indexOfFirst { it.state == MessageState.SENDING }
            val position = when {
                question != -1 -> question + 1
                firstWaiting != -1 -> firstWaiting
                else -> list.size
            }
            val before = list.take(position).map {
                if (it.id == messageId) it.copy(state = MessageState.COMPLETE) else it
            }
            before + reply + list.drop(position)
        }
        _inProgress.value = reply
        return reply.id
    }

    suspend fun add(chunk: AIResponseChunk) = when (chunk) {
        is AIResponseChunk.TextDelta -> changeParts { it.plusText(chunk.text) }
        is AIResponseChunk.ReasoningDelta -> changeParts { it.plusReasoning(chunk.text) }
        is AIResponseChunk.ToolCallRequest ->
            changeParts { it + MessagePart.ToolCall(chunk.toolCallId.orEmpty(), chunk.toolName, chunk.args) }
        else -> Unit
    }

    suspend fun addToolResult(toolCallId: String?, toolName: String, result: String) =
        changeParts { it + MessagePart.ToolResult(toolCallId.orEmpty(), toolName, result) }

    /** Called before every request to the model, which is when its history is saved. */
    fun keep() {
        keptParts = _inProgress.value?.parts.orEmpty()
    }

    /** Called for every reply of the model. A turn has several when tools are used. */
    fun onReply(reply: Message.Assistant) {
        model = reply.metaInfo.modelId ?: modelId
        reply.metaInfo.inputTokensCount?.let { inputTokens = (inputTokens ?: 0) + it }
        reply.metaInfo.outputTokensCount?.let { outputTokens = (outputTokens ?: 0) + it }
        isCutOff = reply.finishReason.orEmpty().lowercase().let { "length" in it || "max_tokens" in it }
    }

    /**
     * Ends the reply. When it was [FinishReason.CANCELLED], what was still being written is removed.
     *
     * @return The finished reply, or null when nothing of it is left.
     */
    fun finish(
        reason: FinishReason,
        state: MessageState = if (reason == FinishReason.ERROR) MessageState.ERROR else MessageState.COMPLETE,
    ): ChatMessage? {
        val reply = _inProgress.value ?: return null
        val parts = if (reason == FinishReason.CANCELLED) keptParts else reply.parts
        val finished = reply.copy(
            parts = parts,
            state = state,
            metadata = MessageMetadata(
                model = model,
                inputTokens = inputTokens,
                outputTokens = outputTokens,
                latencyMs = currentTimeMs() - reply.createdAt,
                finishReason = if (reason == FinishReason.STOP && isCutOff) FinishReason.LENGTH else reason,
            ),
            toolCallsUsed = parts.filterIsInstance<MessagePart.ToolResult>().map { it.toolName },
        )
        // A failed reply stays, even when it's empty: that's where the user sees that it failed.
        if (parts.isEmpty() && state != MessageState.ERROR) remove { it.id == reply.id }
        else change(reply.id) { finished }
        _inProgress.value = null
        return finished.takeIf { parts.isNotEmpty() }
    }

    /** The last user message that was sent, and not dropped before its turn came. */
    fun lastQuestion(): ChatMessage? =
        _messages.value.lastOrNull { it.role == MessageRole.USER && it.state == MessageState.COMPLETE }

    /** Removes the reply [replyId], or when that isn't known, whatever was replied to [messageId]. */
    fun removeReply(messageId: String?, replyId: String?) {
        if (replyId != null) return remove { it.id == replyId }
        val list = _messages.value
        val question = list.indexOfFirst { it.id == messageId }
        val replies = list.drop(question + 1).takeWhile { it.role == MessageRole.ASSISTANT }
        remove { it in replies }
    }

    fun clear() {
        _inProgress.value = null
        _messages.value = emptyList()
    }

    /** What to save. If the app is killed now, this is what the user finds when coming back. */
    fun snapshot(): List<ChatMessage> = _messages.value.map { message ->
        when (message.state) {
            MessageState.SENDING -> message.copy(state = MessageState.ERROR)
            MessageState.STREAMING -> message.copy(parts = keptParts, state = MessageState.ERROR)
            else -> message
        }
    }

    /** Puts a saved conversation in front of the messages that were sent since the app started. */
    fun restore(saved: AgentSession) {
        val messages = saved.transcript.ifEmpty { saved.messageHistory.toTranscript(saved.updatedAt) }
        _messages.update { messages + it }
    }

    private suspend fun changeParts(change: (List<MessagePart>) -> List<MessagePart>) = lock.withLock {
        val reply = _inProgress.value?.let { it.copy(parts = change(it.parts)) } ?: return@withLock
        change(reply.id) { reply }
        _inProgress.value = reply
    }

    private fun remove(which: (ChatMessage) -> Boolean) = _messages.update { it.filterNot(which) }

    private fun change(messageId: String, change: (ChatMessage) -> ChatMessage) =
        _messages.update { list -> list.map { if (it.id == messageId) change(it) else it } }
}

/** Rebuilds the conversation of a session that was saved before transcripts were. */
private fun List<SessionMessage>.toTranscript(savedAt: Long): List<ChatMessage> {
    val messages = mutableListOf<ChatMessage>()
    for (row in this) {
        val id = row.toolCallId.orEmpty()
        // Once a phase is over, koog turns its tool calls and their results into text.
        if (row.toolName == null && row.content.startsWithAny("{\"tool_call_id\"", "{\"tool_name\"")) continue
        val part = when (row.role) {
            "user", "assistant" -> MessagePart.Text(row.content)
            "reasoning" -> MessagePart.Reasoning(row.content)
            "tool_call" -> MessagePart.ToolCall(id, row.toolName.orEmpty(), row.content.toJsonObjectOrEmpty())
            "tool_result" -> MessagePart.ToolResult(id, row.toolName.orEmpty(), row.content)
            else -> continue
        }
        val role = if (row.role == "user") MessageRole.USER else MessageRole.ASSISTANT
        val last = messages.lastOrNull()
        if (role == MessageRole.ASSISTANT && last?.role == role) {
            messages[messages.lastIndex] = last.copy(parts = last.parts + part)
        } else {
            messages += ChatMessage("saved-${messages.size}", role, listOf(part), createdAt = savedAt)
        }
    }
    return messages
}

private fun String.startsWithAny(vararg prefixes: String): Boolean = prefixes.any(::startsWith)
