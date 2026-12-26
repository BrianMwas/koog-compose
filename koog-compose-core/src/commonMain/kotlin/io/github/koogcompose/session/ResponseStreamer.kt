package io.github.koogcompose.session

import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.prompt.streaming.StreamFrame
import ai.koog.utils.time.KoogClock
import io.github.koogcompose.layout.LayoutDirectiveProcessor
import io.github.koogcompose.provider.toAIResponseChunk
import io.github.koogcompose.workflow.EmitLayoutDirectiveTool
import io.github.koogcompose.workflow.StreamingDirectiveAssembler
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow

/**
 * Publishes the model's replies while they arrive, and assembles each one into the message that
 * goes into the history. One instance covers one turn.
 *
 * @param tokenSink Receives visible text, in order.
 * @param layoutProcessor When set, streamed `emit_layout_directive` arguments drive live previews.
 * @param onChunk Receives every chunk, including reasoning, with the number of the reply it is part of.
 */
internal class ResponseStreamer(
    private val tokenSink: MutableSharedFlow<String>? = null,
    private val layoutProcessor: LayoutDirectiveProcessor? = null,
    private val onChunk: suspend (passIndex: Int, chunk: AIResponseChunk) -> Unit = { _, _ -> },
) {
    private var passIndex = -1
    private var hasPublishedText = false
    private var startsNewReply = true

    private val directiveAssembler = StreamingDirectiveAssembler()
    private val directiveCalls = mutableSetOf<Int>()

    /** Publishes a reply that was requested without streaming. */
    suspend fun publish(reply: Message.Assistant) {
        startReply()
        publishText(reply.textContent())
    }

    /**
     * Publishes [frames] and returns the complete reply.
     *
     * koog's own `toMessageResponse()` only reads the "complete" frames. Providers that send nothing
     * but deltas, such as the on-device one, would lose their text there.
     */
    suspend fun collect(frames: Flow<StreamFrame>): Message.Assistant {
        startReply()
        val parts = mutableListOf<MessagePart.ResponsePart>()
        val openText = StringBuilder()
        var openTextAt = 0
        var end: StreamFrame.End? = null

        fun closeText(text: String) {
            if (text.isNotEmpty()) parts.add(openTextAt, MessagePart.Text(text))
            openText.clear()
        }

        frames.collect { frame ->
            when (frame) {
                is StreamFrame.TextDelta -> {
                    if (openText.isEmpty()) openTextAt = parts.size
                    openText.append(frame.text)
                    publishText(frame.text)
                }
                is StreamFrame.TextComplete -> {
                    if (openText.isEmpty()) {
                        openTextAt = parts.size
                        publishText(frame.text)
                    }
                    closeText(frame.text)
                }
                is StreamFrame.ReasoningComplete -> parts += MessagePart.Reasoning(
                    content = frame.content,
                    summary = frame.summary,
                    encrypted = frame.encrypted,
                    id = frame.id,
                )
                is StreamFrame.ToolCallDelta -> previewLayout(frame)
                is StreamFrame.ToolCallComplete -> parts += MessagePart.Tool.Call(
                    id = frame.id,
                    tool = frame.name,
                    args = frame.content.ifBlank { "{}" },
                )
                is StreamFrame.End -> end = frame
                is StreamFrame.ReasoningDelta -> Unit
            }
            if (frame !is StreamFrame.TextDelta) frame.toAIResponseChunk()?.let { onChunk(passIndex, it) }
        }
        closeText(openText.toString())

        return Message.Assistant(
            parts = parts,
            metaInfo = end?.metaInfo ?: ResponseMetaInfo.create(KoogClock.System),
            finishReason = end?.finishReason,
        )
    }

    private fun startReply() {
        passIndex++
        startsNewReply = true
    }

    private suspend fun publishText(text: String) {
        if (text.isEmpty()) return
        // "Let me check." and the answer after the tool call are separate replies in one turn.
        if (startsNewReply && hasPublishedText) tokenSink?.emit("\n\n")
        startsNewReply = false
        hasPublishedText = true
        tokenSink?.emit(text)
        onChunk(passIndex, AIResponseChunk.TextDelta(text))
    }

    /**
     * Pushes a best-effort preview so the UI animates in as the JSON streams. The directive itself
     * still commits when the tool runs, and the two reconcile idempotently.
     */
    private fun previewLayout(frame: StreamFrame.ToolCallDelta) {
        val processor = layoutProcessor ?: return
        val call = frame.index ?: 0
        if (frame.name != null) {
            directiveAssembler.startCall(call)
            if (frame.name == EmitLayoutDirectiveTool.TOOL_NAME) directiveCalls += call else directiveCalls -= call
        }
        if (call !in directiveCalls) return
        directiveAssembler.consume(call, frame.content)?.let(processor::send)
    }
}
