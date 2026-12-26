package io.github.koogcompose.ui.state

import io.github.koogcompose.event.KoogEvent
import io.github.koogcompose.provider.AIProvider
import io.github.koogcompose.security.AuditLogger
import io.github.koogcompose.security.PermissionManager
import io.github.koogcompose.session.AIResponseChunk
import io.github.koogcompose.session.AgentActivity
import io.github.koogcompose.session.Attachment
import io.github.koogcompose.session.ChatMessage
import io.github.koogcompose.session.ChatSession
import io.github.koogcompose.session.ChatSessionState
import io.github.koogcompose.session.KoogComposeContext
import io.github.koogcompose.session.KoogSessionHandle
import io.github.koogcompose.session.MessageRole
import io.github.koogcompose.session.MessageState
import io.github.koogcompose.session.isRunning
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.time.Clock

/**
 * Adapts a [KoogSessionHandle] into the [ChatSession] interface that [ChatState] requires.
 *
 * The messages are built from [KoogSessionHandle.events], because every turn needs its own reply and
 * [KoogSessionHandle.activity] can skip values. The rest of the state mirrors the activity:
 * - [AgentActivity.Reasoning]       → isStreaming=true, streamingContent="" (shimmer, no text yet)
 * - [AgentActivity.Thinking]        → isStreaming=true, streamingContent=partial response
 * - [AgentActivity.Executing]       → isStreaming=true, streamingContent=tool name
 * - [AgentActivity.WaitingForInput] → isStreaming=true, streamingContent=""
 * - [AgentActivity.Blocked]         → isStreaming=false, error=fallback message
 * - [AgentActivity.Completed]       → isStreaming=false
 * - [AgentActivity.Failed]          → isStreaming=false, error=error message
 * - [AgentActivity.Idle]            → isStreaming=false
 */
internal class HandleBackedChatSession(
    private val handle: KoogSessionHandle,
    scope: CoroutineScope,
    // Not an override: ChatSession reads it while it's being constructed, before this class has set it.
    initialContext: KoogComposeContext<*>,
    provider: AIProvider = initialContext.createProvider(),
) : ChatSession(
    initialContext = initialContext,
    provider       = provider,
    scope          = scope,
) {
    private val messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    private val messageCount = MutableStateFlow(0)

    /** The message that the running turn writes its reply to. */
    private var replyId: String? = null
    private var replyPassIndex = 0

    override val state: StateFlow<ChatSessionState> =
        combine(messages, handle.activity, handle.activityDetail, ::toState).stateIn(
            scope = scope,
            started = SharingStarted.Eagerly,
            initialValue = toState(emptyList(), handle.activity.value, handle.activityDetail.value),
        )

    override val events: SharedFlow<KoogEvent> get() = handle.events

    override val permissionManager: PermissionManager = handle.permissionManager ?: PermissionManager(
        auditLogger = AuditLogger(),
        requireConfirmationForSensitive = false,
        userId = null,
    )

    init {
        // Undispatched, so that it's already listening when the first message is sent.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            handle.events.collect(::onEvent)
        }
        // A cancelled turn has no event that ends it.
        scope.launch {
            handle.activity.filter { it == AgentActivity.Idle }.collect { finishReply(MessageState.COMPLETE) }
        }
    }

    // ── Messages ──────────────────────────────────────────────────────────────

    private fun onEvent(event: KoogEvent) {
        when (event) {
            is KoogEvent.TurnStarted -> startReply(to = event.text)
            is KoogEvent.ProviderChunkReceived -> {
                val chunk = event.chunk
                if (chunk is AIResponseChunk.TextDelta) appendToReply(chunk.text, event.passIndex)
            }
            is KoogEvent.TurnCompleted, is KoogEvent.AgentStuck -> finishReply(MessageState.COMPLETE)
            is KoogEvent.TurnFailed -> finishReply(MessageState.ERROR)
            else -> Unit
        }
    }

    private fun startReply(to: String) {
        finishReply(MessageState.COMPLETE)
        val reply = newMessage(MessageRole.ASSISTANT, content = "", state = MessageState.STREAMING)
        replyId = reply.id
        replyPassIndex = 0
        messages.update { list ->
            // More messages can be waiting behind the one that this turn answers.
            val lastReply = list.indexOfLast { it.role == MessageRole.ASSISTANT }
            val question = list.withIndex().firstOrNull { (index, message) ->
                index > lastReply && message.role == MessageRole.USER && message.content == to
            }
            val position = question?.let { it.index + 1 } ?: list.size
            list.take(position) + reply + list.drop(position)
        }
    }

    private fun appendToReply(text: String, passIndex: Int) = updateReply { reply ->
        // What the agent says before and after using a tool are separate paragraphs.
        val separator = if (passIndex != replyPassIndex && reply.content.isNotEmpty()) "\n\n" else ""
        replyPassIndex = passIndex
        reply.copy(content = reply.content + separator + text)
    }

    private fun finishReply(state: MessageState) {
        updateReply { reply ->
            // Nothing was said, for example because the turn was cancelled right away.
            if (reply.content.isEmpty() && state == MessageState.COMPLETE) null else reply.copy(state = state)
        }
        replyId = null
    }

    /** @param change Returns the new message, or null to remove it. */
    private fun updateReply(change: (ChatMessage) -> ChatMessage?) {
        val list = messages.value
        val reply = list.find { it.id == replyId } ?: return
        val changed = change(reply)
        messages.update { current ->
            current.mapNotNull { message -> if (message.id == reply.id) changed else message }
        }
    }

    private fun newMessage(
        role: MessageRole,
        content: String,
        state: MessageState,
        attachments: List<Attachment> = emptyList(),
    ): ChatMessage {
        messageCount.update { it + 1 }
        return ChatMessage(
            id          = "message-${messageCount.value}",
            role        = role,
            content     = content,
            state       = state,
            attachments = attachments,
            timestampMs = Clock.System.now().toEpochMilliseconds(),
        )
    }

    // ── ChatSession overrides ─────────────────────────────────────────────────

    override fun send(text: String, attachments: List<Attachment>) {
        if (text.isBlank() && attachments.isEmpty()) return
        val message = newMessage(MessageRole.USER, text, MessageState.COMPLETE, attachments)
        messages.update { it + message }
        handle.send(text)
    }

    override fun cancel() = handle.cancel()

    override fun regenerate() { /* not supported on handle runtime */ }

    override fun clearHistory() {
        replyId = null
        messages.value = emptyList()
        handle.reset()
    }

    override fun withContext(additionalContext: String): ChatSession = this

    override fun close() { /* scope lifecycle owned by rememberCoroutineScope() */ }

    private fun toState(messages: List<ChatMessage>, activity: AgentActivity, detail: String) = ChatSessionState(
        messages         = messages,
        isStreaming      = activity.isRunning,
        streamingContent = when (activity) {
            is AgentActivity.Thinking  -> detail
            is AgentActivity.Executing -> detail
            else                       -> ""
        },
        error            = when (activity) {
            is AgentActivity.Failed  -> activity.error.message
            is AgentActivity.Blocked -> detail
            else                     -> null
        },
    )
}
