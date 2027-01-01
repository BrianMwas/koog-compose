package io.github.koogcompose.session

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.time.Clock

/**
 * Represents the role of a message in the conversation.
 */
public enum class MessageRole {
    USER,
    ASSISTANT,
    SYSTEM,
    TOOL
}

/**
 * Distinguishes between a tool call request and its result.
 */
public enum class ToolMessageKind {
    CALL,
    RESULT
}

/**
 * The current state of a [ChatMessage].
 */
public enum class MessageState {
    /** Waits for the turns before it. */
    SENDING,

    /** The reply is being written. */
    STREAMING,
    COMPLETE,

    /** A reply that failed or was interrupted, or a user message that was never sent. */
    ERROR
}

/** Why the model stopped writing a reply, or why its turn ended. */
public enum class FinishReason {
    STOP,

    /** The reply reached the token limit and is cut off. */
    LENGTH,
    TOOL_CALLS,
    ERROR,
    CANCELLED
}

/**
 * One piece of a [ChatMessage]. A message holds its parts in the order they were produced, for example
 * reasoning, a tool call, its result and then the answer.
 */
@Serializable
public sealed class MessagePart {

    @Serializable
    @SerialName("text")
    public data class Text(val text: String) : MessagePart()

    /** What the model thought before it replied. */
    @Serializable
    @SerialName("reasoning")
    public data class Reasoning(val text: String) : MessagePart()

    @Serializable
    @SerialName("tool_call")
    public data class ToolCall(
        val id: String,
        val toolName: String,
        val args: JsonObject,
    ) : MessagePart()

    /** @property id The ID of the [ToolCall] that this is the result of. */
    @Serializable
    @SerialName("tool_result")
    public data class ToolResult(
        val id: String,
        val toolName: String,
        val result: String,
    ) : MessagePart()

    @Serializable
    @SerialName("file")
    public data class File(
        val url: String,
        val mediaType: String,
        val filename: String? = null,
        val sizeBytes: Long? = null,
        val durationMs: Long? = null,
    ) : MessagePart()

    /** Something the reply is based on, such as a web page. */
    @Serializable
    @SerialName("source")
    public data class Source(
        val url: String,
        val title: String? = null,
    ) : MessagePart()
}

/**
 * How a reply came about.
 *
 * @property inputTokens Sent to the model. A turn that uses tools makes several requests, which add up.
 * @property outputTokens Written by the model, also over the whole turn.
 * @property latencyMs From the start of the turn to the end of the reply, including the tools.
 */
@Serializable
public data class MessageMetadata(
    val model: String? = null,
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
    val latencyMs: Long? = null,
    val finishReason: FinishReason? = null,
)

/**
 * A message in a conversation.
 *
 * @property createdAt Milliseconds since the epoch.
 * @property toolCallsUsed The names of the tools that ran successfully for this reply.
 */
@Serializable
public data class ChatMessage(
    val id: String,
    val role: MessageRole,
    val parts: List<MessagePart>,
    val metadata: MessageMetadata? = null,
    val createdAt: Long = Clock.System.now().toEpochMilliseconds(),
    val state: MessageState = MessageState.COMPLETE,
    val toolCallsUsed: List<String> = emptyList(),
) {
    /** The visible text, without reasoning and tools. What was said before and after a tool are separate paragraphs. */
    val textContent: String
        get() = parts.filterIsInstance<MessagePart.Text>().joinToString("\n\n") { it.text }

    /** The [MessagePart.File] parts. */
    val attachments: List<Attachment>
        get() = parts.filterIsInstance<MessagePart.File>().map { it.toAttachment() }

    /** In a [MessageRole.TOOL] message, the tool that was called. */
    val toolName: String?
        get() = when (val part = toolPart) {
            is MessagePart.ToolCall -> part.toolName
            is MessagePart.ToolResult -> part.toolName
            else -> null
        }

    /** In a [MessageRole.TOOL] message, the ID that connects a call to its result. */
    val toolCallId: String?
        get() = when (val part = toolPart) {
            is MessagePart.ToolCall -> part.id
            is MessagePart.ToolResult -> part.id
            else -> null
        }?.ifEmpty { null }

    /** In a [MessageRole.TOOL] message, whether it is a call or a result. */
    val toolKind: ToolMessageKind?
        get() = when (toolPart) {
            is MessagePart.ToolCall -> ToolMessageKind.CALL
            is MessagePart.ToolResult -> ToolMessageKind.RESULT
            else -> null
        }

    /** The text, or in a [MessageRole.TOOL] message the arguments of the call or the result. */
    @Deprecated("Use textContent, or parts for tool calls and results.", ReplaceWith("textContent"))
    val content: String
        get() = when (val part = toolPart) {
            is MessagePart.ToolCall -> part.args.toString()
            is MessagePart.ToolResult -> part.result
            else -> textContent
        }

    @Deprecated("Renamed to createdAt.", ReplaceWith("createdAt"))
    val timestampMs: Long
        get() = createdAt

    private val toolPart: MessagePart?
        get() = if (role == MessageRole.TOOL) parts.firstOrNull() else null

    @Deprecated("Pass parts instead of content.")
    public constructor(
        id: String,
        role: MessageRole,
        content: String,
        state: MessageState = MessageState.COMPLETE,
        attachments: List<Attachment> = emptyList(),
        toolCallsUsed: List<String> = emptyList(),
        toolName: String? = null,
        toolCallId: String? = null,
        toolKind: ToolMessageKind? = null,
        timestampMs: Long,
    ) : this(
        id = id,
        role = role,
        parts = when {
            role != MessageRole.TOOL -> messageParts(content, attachments)
            toolKind == ToolMessageKind.CALL ->
                listOf(MessagePart.ToolCall(toolCallId.orEmpty(), toolName.orEmpty(), content.toJsonObjectOrEmpty()))
            else -> listOf(MessagePart.ToolResult(toolCallId.orEmpty(), toolName.orEmpty(), content))
        },
        createdAt = timestampMs,
        state = state,
        toolCallsUsed = toolCallsUsed,
    )
}

/**
 * Represents an attachment (image, file, or audio) in the conversation.
 * Contains both data metadata for the LLM and display metadata for the UI.
 */
public sealed class Attachment {
    public abstract val uri: String
    public abstract val displayName: String

    public data class Image(
        override val uri: String,
        override val displayName: String = "Image",
    ) : Attachment()

    public data class Document(
        override val uri: String,
        override val displayName: String,
        val mimeType: String,
        val sizeBytes: Long? = null,
    ) : Attachment()

    public data class Audio(
        override val uri: String,
        override val displayName: String = "Voice message",
        val durationMs: Long? = null,
    ) : Attachment()
}

/** The same attachment as part of a message. [toAttachment] is the reverse. */
public fun Attachment.toMessagePart(): MessagePart.File = when (this) {
    is Attachment.Image -> MessagePart.File(uri, mediaTypeOf("image", uri), displayName)
    is Attachment.Document -> MessagePart.File(uri, mimeType, displayName, sizeBytes = sizeBytes)
    is Attachment.Audio -> MessagePart.File(uri, mediaTypeOf("audio", uri), displayName, durationMs = durationMs)
}

public fun MessagePart.File.toAttachment(): Attachment {
    val name = filename ?: url.substringBefore('?').substringAfterLast('/')
    return when (mediaType.substringBefore('/')) {
        "image" -> Attachment.Image(url, name)
        "audio" -> Attachment.Audio(url, name, durationMs)
        else -> Attachment.Document(url, name, mediaType, sizeBytes)
    }
}

/** The file extension as a subtype, or `*` when the URI doesn't have one, as with Android's `content://` URIs. */
private fun mediaTypeOf(type: String, uri: String): String {
    val extension = uri.substringBefore('?').substringBefore('#')
        .substringAfterLast('/').substringAfterLast('.', "").lowercase()
    val subtype = when (extension) {
        "" -> "*"
        "jpg" -> "jpeg"
        "mp3" -> "mpeg"
        else -> extension
    }
    return "$type/$subtype"
}

internal fun messageParts(text: String, attachments: List<Attachment> = emptyList()): List<MessagePart> =
    attachments.map { it.toMessagePart() } +
        listOfNotNull(MessagePart.Text(text).takeIf { text.isNotEmpty() })

/** Adds streamed text. It continues the last part, unless something else came in between. */
internal fun List<MessagePart>.plusText(text: String): List<MessagePart> {
    val last = lastOrNull()
    return when {
        text.isEmpty() -> this
        last is MessagePart.Text -> dropLast(1) + MessagePart.Text(last.text + text)
        else -> this + MessagePart.Text(text)
    }
}

/** Adds streamed reasoning. It continues the last part, unless something else came in between. */
internal fun List<MessagePart>.plusReasoning(text: String): List<MessagePart> {
    val last = lastOrNull()
    return when {
        text.isEmpty() -> this
        last is MessagePart.Reasoning -> dropLast(1) + MessagePart.Reasoning(last.text + text)
        else -> this + MessagePart.Reasoning(text)
    }
}

/** What the model sent as arguments. Models sometimes send none, or something that isn't an object. */
internal fun String.toJsonObjectOrEmpty(): JsonObject = try {
    Json.parseToJsonElement(this) as? JsonObject
} catch (_: SerializationException) {
    null
} ?: JsonObject(emptyMap())
