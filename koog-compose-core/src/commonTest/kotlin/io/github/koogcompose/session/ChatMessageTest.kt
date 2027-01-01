package io.github.koogcompose.session

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChatMessageTest {

    private val message = ChatMessage(
        id = "1",
        role = MessageRole.ASSISTANT,
        parts = listOf(
            MessagePart.Reasoning("I should look."),
            MessagePart.Text("Let me check."),
            MessagePart.ToolCall("call-1", "search", buildJsonObject { put("query", "weather") }),
            MessagePart.ToolResult("call-1", "search", "Sunny"),
            MessagePart.Source("https://example.com", "Example"),
            MessagePart.File("https://example.com/map.png", "image/png", "map.png"),
            MessagePart.Text("It's sunny."),
        ),
        metadata = MessageMetadata("some-model", 100, 20, 1_500, FinishReason.STOP),
        createdAt = 42,
        toolCallsUsed = listOf("search"),
    )

    @Test
    fun `a message with every kind of part survives being saved`() {
        val saved = AgentSession("session", "main", emptyList(), createdAt = 1, updatedAt = 2, transcript = listOf(message))

        val loaded = Json.decodeFromString<AgentSession>(Json.encodeToString(saved))

        assertEquals(saved, loaded)
    }

    @Test
    fun `a session that was saved before transcripts existed still loads`() {
        val json = """{"sessionId":"s","currentPhaseName":"main","messageHistory":[],"createdAt":1,"updatedAt":2}"""

        assertEquals(emptyList(), Json.decodeFromString<AgentSession>(json).transcript)
    }

    @Test
    fun `the text leaves out reasoning and tools`() {
        assertEquals("Let me check.\n\nIt's sunny.", message.textContent)
    }

    @Test
    fun `attachments become file parts and back`() {
        val attachments = listOf(
            Attachment.Image("content://media/1", "Photo"),
            Attachment.Document("file:///a/report.pdf", "Report", "application/pdf", 1_000),
            Attachment.Audio("file:///a/note.mp3", "Note", 3_000),
        )

        val files = attachments.map { it.toMessagePart() }

        assertEquals(listOf("image/*", "application/pdf", "audio/mpeg"), files.map { it.mediaType })
        assertEquals(attachments, files.map { it.toAttachment() })
    }

    @Test
    @Suppress("DEPRECATION")
    fun `messages created the old way mean the same`() {
        val text = ChatMessage(
            id = "1",
            role = MessageRole.USER,
            content = "Look",
            attachments = listOf(Attachment.Image("https://example.com/a.jpg")),
            timestampMs = 42,
        )
        val call = ChatMessage(
            id = "2",
            role = MessageRole.TOOL,
            content = """{"query":"weather"}""",
            toolName = "search",
            toolCallId = "call-1",
            toolKind = ToolMessageKind.CALL,
            timestampMs = 42,
        )

        assertEquals("Look", text.content)
        assertEquals("Look", text.textContent)
        assertEquals(listOf<Attachment>(Attachment.Image("https://example.com/a.jpg")), text.attachments)
        assertNull(text.toolName)

        val part = call.parts.single() as MessagePart.ToolCall
        assertEquals(JsonPrimitive("weather"), part.args["query"])
        assertEquals("""{"query":"weather"}""", call.content)
        assertEquals(listOf("search", "call-1", ToolMessageKind.CALL), listOf(call.toolName, call.toolCallId, call.toolKind))
    }

    @Test
    fun `tool arguments that aren't an object don't break the message`() {
        assertTrue("".toJsonObjectOrEmpty().isEmpty())
        assertTrue("[1]".toJsonObjectOrEmpty().isEmpty())
        assertTrue("{oops".toJsonObjectOrEmpty().isEmpty())
    }
}
