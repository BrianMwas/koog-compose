package io.github.koogcompose.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import io.github.koogcompose.session.Attachment
import io.github.koogcompose.session.ChatMessage
import io.github.koogcompose.session.MessagePart
import io.github.koogcompose.session.MessageState
import io.github.koogcompose.session.MessageRole
import io.github.koogcompose.session.ToolMessageKind
import io.github.koogcompose.session.toAttachment
import io.github.koogcompose.ui.LocalChatColors
import io.github.koogcompose.ui.LocalChatShapes
import io.github.koogcompose.ui.state.ChatState

// ─── Public overloads ─────────────────────────────────────────────────────────

/**
 * Renders a scrollable list of chat messages from the current session state.
 *
 * This composable automatically collects the latest messages from [chatState.sessionStateFlow]
 * and displays them in a Material Design lazy column. Messages are filtered based on their
 * role (user, assistant, system, tool) to control what gets displayed.
 *
 * @param chatState The [ChatState] holding the active session and UI state.
 * @param modifier Modifier to apply to the message list container.
 * @param showSystemMessages If true, displays system/instruction messages (default: false).
 * @param showToolCallMessages If true, also shows what tools were called with, and the tools that move
 *        between phases and agents (default: false). Which tools ran and what they returned is always shown.
 * @param onRegenerate Called by the "Regenerate" button under the last reply, or "Try again" under a
 *        question that has no reply. Null hides the button. It is also hidden while the agent works.
 * @param messageContent Optional custom lambda to render each message. If null, uses [DefaultChatMessage].
 *
 * Example:
 * ```kotlin
 * ChatMessageList(
 *     chatState = chatState,
 *     modifier = Modifier.fillMaxSize(),
 *     showSystemMessages = false,
 *     messageContent = { message ->
 *         MyCustomMessageBubble(message)
 *     }
 * )
 * ```
 */
@Composable
public fun ChatMessageList(
    chatState: ChatState,
    modifier: Modifier = Modifier,
    showSystemMessages: Boolean = false,
    showToolCallMessages: Boolean = false,
    onRegenerate: (() -> Unit)? = chatState::regenerate,
    messageContent: @Composable ((ChatMessage) -> Unit)? = null,
): Unit {
    val sessionState by chatState.sessionStateFlow.collectAsState()
    ChatMessageList(
        messages = sessionState.messages,
        modifier = modifier,
        showSystemMessages = showSystemMessages,
        showToolCallMessages = showToolCallMessages,
        onRegenerate = onRegenerate.takeUnless { sessionState.isStreaming },
        messageContent = messageContent,
    )
}

/**
 * Renders a scrollable list of chat messages from a static list.
 *
 * This overload is useful for preview, testing, or when you already have
 * a list of messages and want to render them directly without connecting to [ChatState].
 *
 * @param messages List of [ChatMessage] objects to display.
 * @param modifier Modifier to apply to the list container.
 * @param showSystemMessages If true, includes system/instruction messages (default: false).
 * @param showToolCallMessages If true, also shows what tools were called with, and the tools that move
 *        between phases and agents (default: false). Which tools ran and what they returned is always shown.
 * @param onRegenerate When set, a "Regenerate" button under the last reply calls it.
 * @param messageContent Optional custom composable for each message. Defaults to [DefaultChatMessage].
 */
@Composable
public fun ChatMessageList(
    messages: List<ChatMessage>,
    modifier: Modifier = Modifier,
    showSystemMessages: Boolean = false,
    showToolCallMessages: Boolean = false,
    onRegenerate: (() -> Unit)? = null,
    messageContent: @Composable ((ChatMessage) -> Unit)? = null,
): Unit {
    val visibleMessages = messages.filter { message ->
        when (message.role) {
            MessageRole.SYSTEM -> showSystemMessages
            MessageRole.TOOL -> when (message.toolKind) {
                ToolMessageKind.CALL -> showToolCallMessages
                ToolMessageKind.RESULT -> true
                null -> true
            }
            MessageRole.USER,
            MessageRole.ASSISTANT -> true
        }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(visibleMessages, key = ChatMessage::id) { message ->
            if (messageContent != null) {
                messageContent(message)
            } else {
                // Only the last turn can be run again. When it was stopped before the agent wrote
                // anything, there is no reply, and the button goes under the question.
                val canRegenerate = message.id == visibleMessages.last().id && when (message.role) {
                    MessageRole.ASSISTANT -> message.state != MessageState.STREAMING
                    MessageRole.USER -> message.state == MessageState.COMPLETE
                    else -> false
                }
                DefaultChatMessage(message, showToolCallMessages, onRegenerate.takeIf { canRegenerate })
            }
        }
    }
}

// ─── Default message bubble ───────────────────────────────────────────────────

@Composable
private fun DefaultChatMessage(
    message: ChatMessage,
    showToolCalls: Boolean,
    onRegenerate: (() -> Unit)?,
) {
    val colors = LocalChatColors.current
    val isUser = message.role == MessageRole.USER

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (isUser) {
            UserBubble(message)
        } else if (message.role == MessageRole.TOOL) {
            val toolName = message.toolName
            if (!toolName.isNullOrBlank()) {
                Text(toolName, style = MaterialTheme.typography.labelSmall, color = colors.timestamp)
            }
            @Suppress("DEPRECATION")
            Bubble(
                background = MaterialTheme.colorScheme.secondaryContainer,
                text = message.content,
                textColor = MaterialTheme.colorScheme.onSecondaryContainer,
            )
        } else {
            ReplyParts(message, showToolCalls)
        }

        when (message.state) {
            MessageState.STREAMING -> if (message.parts.isEmpty()) {
                Bubble(background = colors.assistantBubble, text = "…", textColor = colors.assistantText)
            }
            MessageState.ERROR -> Text(
                text = if (isUser) "Not sent" else "This reply didn't finish",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
            )
            else -> Unit
        }

        if (onRegenerate != null) {
            TextButton(onClick = onRegenerate) {
                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                Text(if (isUser) "Try again" else "Regenerate", modifier = Modifier.padding(start = 4.dp))
            }
        }
    }
}

@Composable
private fun UserBubble(message: ChatMessage) {
    val colors = LocalChatColors.current
    val shape = LocalChatShapes.current.userBubble

    Column(
        modifier = Modifier
            .widthIn(max = 280.dp)
            .background(colors.userBubble, shape)
            .clip(shape)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (message.attachments.isNotEmpty()) {
            // Map core Attachment → UI ChatAttachment at the rendering boundary.
            // This keeps the session model clean and the UI enrichment in one place.
            AttachmentList(
                attachments = message.attachments.map { it.toUI() },
                isUser = true,
                bubbleShape = shape,
                contentColor = colors.userText,
            )
        }
        if (message.textContent.isNotBlank()) {
            Text(
                text = message.textContent,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.userText,
                textAlign = TextAlign.End,
            )
        }
    }
}

/** The parts of a reply, in the order they were produced. */
@Composable
private fun ReplyParts(message: ChatMessage, showToolCalls: Boolean) {
    val colors = LocalChatColors.current
    val calls = message.parts.filterIsInstance<MessagePart.ToolCall>()
    val results = pairResults(message.parts)

    message.parts.forEach { part ->
        when (part) {
            is MessagePart.Text ->
                if (part.text.isNotBlank()) Bubble(colors.assistantBubble, part.text, colors.assistantText)
            is MessagePart.Reasoning -> ReasoningBlock(part.text)
            is MessagePart.ToolCall ->
                if (showToolCalls || !isPlumbing(part.toolName)) {
                    ToolBlock(part.toolName, part.args.toString().takeIf { showToolCalls }, results[part]?.result)
                }
            // Only the ones without a call. The others are shown with their call.
            is MessagePart.ToolResult ->
                if (calls.none { results[it] === part } && (showToolCalls || !isPlumbing(part.toolName))) {
                    ToolBlock(part.toolName, args = null, result = part.result)
                }
            is MessagePart.File -> Column(Modifier.widthIn(max = 280.dp)) {
                AttachmentList(
                    attachments = listOf(part.toAttachment().toUI()),
                    isUser = false,
                    bubbleShape = LocalChatShapes.current.assistantBubble,
                    contentColor = colors.assistantText,
                )
            }
            is MessagePart.Source -> SourceLink(part)
        }
    }
}

/** Which result belongs to which call: by ID, and for providers that don't use any, by name in order. */
private fun pairResults(parts: List<MessagePart>): Map<MessagePart.ToolCall, MessagePart.ToolResult> {
    val open = parts.filterIsInstance<MessagePart.ToolResult>().toMutableList()
    val pairs = mutableMapOf<MessagePart.ToolCall, MessagePart.ToolResult>()
    for (call in parts.filterIsInstance<MessagePart.ToolCall>()) {
        val index = open.indexOfFirst {
            if (call.id.isNotEmpty()) it.id == call.id else it.toolName == call.toolName
        }
        if (index != -1) pairs[call] = open.removeAt(index)
    }
    return pairs
}

/** Tools that the framework adds to move between phases and agents, and to change the layout. */
private fun isPlumbing(toolName: String): Boolean =
    toolName.startsWith("transition_to_") || toolName.startsWith("handoff_to_") ||
        toolName == "emit_layout_directive"

@Composable
private fun Bubble(background: Color, text: String, textColor: Color) {
    val shape = LocalChatShapes.current.assistantBubble
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = textColor,
        modifier = Modifier
            .widthIn(max = 280.dp)
            .background(background, shape)
            .clip(shape)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    )
}

@Composable
private fun ToolBlock(toolName: String, args: String?, result: String?) {
    Column(
        modifier = Modifier
            .widthIn(max = 280.dp)
            .background(MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.shapes.small)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        val color = MaterialTheme.colorScheme.onSecondaryContainer
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(Icons.Default.Build, contentDescription = null, tint = color, modifier = Modifier.size(14.dp))
            Text(
                text = if (result == null) "$toolName…" else toolName,
                style = MaterialTheme.typography.labelMedium,
                color = color,
            )
        }
        for (text in listOfNotNull(args, result)) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = color,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun SourceLink(source: MessagePart.Source) {
    val uriHandler = LocalUriHandler.current
    Text(
        text = source.title ?: source.url,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary,
        textDecoration = TextDecoration.Underline,
        // Not every URL has an app that opens it.
        modifier = Modifier.clickable { runCatching { uriHandler.openUri(source.url) } },
    )
}

// ─── Attachment rendering ─────────────────────────────────────────────────────

@Composable
private fun AttachmentList(
    attachments: List<ChatAttachment>,
    isUser: Boolean,
    bubbleShape: Shape,
    contentColor: Color,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        attachments.forEach { attachment ->
            when (attachment) {
                is ChatAttachment.Image -> ImageAttachment(attachment, bubbleShape)
                is ChatAttachment.File  -> FileAttachment(attachment, contentColor)
                is ChatAttachment.Audio -> AudioAttachment(attachment, contentColor, isUser)
            }
        }
    }
}

@Composable
private fun ImageAttachment(
    attachment: ChatAttachment.Image,
    bubbleShape: Shape,
) {
    AsyncImage(
        model = ImageRequest.Builder(LocalPlatformContext.current)
            .data(attachment.uri)
            .build(),
        contentDescription = attachment.displayName,
        contentScale = ContentScale.Crop,
        modifier = Modifier
            .fillMaxWidth()
            .height(180.dp)
            .clip(bubbleShape),
    )
}

@Composable
private fun FileAttachment(
    attachment: ChatAttachment.File,
    contentColor: Color,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(contentColor.copy(alpha = 0.12f))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = Icons.AutoMirrored.Filled.InsertDriveFile,
            contentDescription = null,
            tint = contentColor,
            modifier = Modifier.size(20.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = attachment.displayName,
                style = MaterialTheme.typography.labelMedium,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            attachment.sizeBytes?.let { bytes ->
                Text(
                    text = formatFileSize(bytes),
                    style = MaterialTheme.typography.labelSmall,
                    color = contentColor.copy(alpha = 0.7f),
                )
            }
        }
    }
}

@Composable
private fun AudioAttachment(
    attachment: ChatAttachment.Audio,
    contentColor: Color,
    isUser: Boolean,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(contentColor.copy(alpha = 0.12f))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = Icons.Default.Mic,
            contentDescription = "Voice message",
            tint = contentColor,
            modifier = Modifier.size(20.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = if (isUser) "Voice message" else attachment.displayName,
                style = MaterialTheme.typography.labelMedium,
                color = contentColor,
            )
            attachment.durationMs?.let { ms ->
                Text(
                    text = formatDuration(ms),
                    style = MaterialTheme.typography.labelSmall,
                    color = contentColor.copy(alpha = 0.7f),
                )
            }
        }
    }
}

// ─── Formatters ───────────────────────────────────────────────────────────────

private fun formatFileSize(bytes: Long): String = when {
    bytes < 1_024L     -> "$bytes B"
    bytes < 1_048_576L -> "${bytes / 1_024} KB"
    else               -> "${(bytes / 1_048_576.0).toString().take(4)} MB"
}

private fun formatDuration(ms: Long): String {
    val totalSeconds = ms / 1_000
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return "${minutes}:${seconds.toString().padStart(2, '0')}"
}
