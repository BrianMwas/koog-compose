package io.github.koogcompose.ui.state

import io.github.koogcompose.event.KoogEvent
import io.github.koogcompose.provider.AIProvider
import io.github.koogcompose.security.AuditLogger
import io.github.koogcompose.security.PermissionManager
import io.github.koogcompose.session.AgentActivity
import io.github.koogcompose.session.Attachment
import io.github.koogcompose.session.ChatMessage
import io.github.koogcompose.session.ChatSession
import io.github.koogcompose.session.ChatSessionState
import io.github.koogcompose.session.KoogComposeContext
import io.github.koogcompose.session.KoogSessionHandle
import io.github.koogcompose.session.MessageRole
import io.github.koogcompose.session.isRunning
import io.github.koogcompose.session.toMessagePart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update

/**
 * Adapts a [KoogSessionHandle] into the [ChatSession] interface that [ChatState] requires.
 *
 * The messages are [KoogSessionHandle.messages]. The rest of the state mirrors the activity:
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
    /**
     * Attachments of the messages sent from here, by message ID. The agent only gets the text, but the
     * user should still see what they attached.
     */
    private val attachmentsById = MutableStateFlow<Map<String, List<Attachment>>>(emptyMap())

    private val messages = combine(handle.messages, attachmentsById, ::withAttachments)

    override val state: StateFlow<ChatSessionState> =
        combine(messages, handle.activity, handle.activityDetail, ::toState).stateIn(
            scope = scope,
            started = SharingStarted.Eagerly,
            initialValue = toState(handle.messages.value, handle.activity.value, handle.activityDetail.value),
        )

    override val events: SharedFlow<KoogEvent> get() = handle.events

    override val permissionManager: PermissionManager = handle.permissionManager ?: PermissionManager(
        auditLogger = AuditLogger(),
        requireConfirmationForSensitive = false,
        userId = null,
    )

    private fun withAttachments(
        messages: List<ChatMessage>,
        attachments: Map<String, List<Attachment>>,
    ): List<ChatMessage> = messages.map { message ->
        val files = attachments[message.id] ?: return@map message
        message.copy(parts = files.map { it.toMessagePart() } + message.parts)
    }

    // ── ChatSession overrides ─────────────────────────────────────────────────

    override fun send(text: String, attachments: List<Attachment>) {
        if (text.isBlank() && attachments.isEmpty()) return
        val before = handle.messages.value.mapTo(mutableSetOf()) { it.id }
        handle.send(text)
        if (attachments.isEmpty()) return
        // The handle adds the message before it returns.
        val sent = handle.messages.value.lastOrNull { it.role == MessageRole.USER && it.id !in before } ?: return
        attachmentsById.update { it + (sent.id to attachments) }
    }

    override fun cancel() = handle.cancel()

    override fun regenerate() = handle.regenerate()

    override fun clearHistory() {
        attachmentsById.value = emptyMap()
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
