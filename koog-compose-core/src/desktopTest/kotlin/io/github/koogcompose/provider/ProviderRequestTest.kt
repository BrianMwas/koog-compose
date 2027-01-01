package io.github.koogcompose.provider

import ai.koog.prompt.executor.clients.LLMClient
import ai.koog.prompt.executor.llms.MultiLLMPromptExecutor
import com.sun.net.httpserver.HttpServer
import io.github.koogcompose.phase.PhaseRegistry
import io.github.koogcompose.session.ChatMessage
import io.github.koogcompose.session.FinishReason
import io.github.koogcompose.session.KoogComposeContext
import io.github.koogcompose.session.KoogConfig
import io.github.koogcompose.session.MessagePart
import io.github.koogcompose.session.PhaseSession
import io.github.koogcompose.session.TURN_TIMEOUT
import io.github.koogcompose.session.TestTool
import io.github.koogcompose.session.koogCompose
import io.github.koogcompose.session.turn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Runs whole turns against a local server that answers like the real ones, to see what is sent to them. */
class ProviderRequestTest {

    private val requests = CopyOnWriteArrayList<JsonObject>()
    private val replies = ArrayDeque<String>()
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { exchange ->
            requests += Json.parseToJsonElement(exchange.requestBody.reader().readText()).jsonObject
            val isOllama = exchange.requestURI.path == "/api/chat"
            exchange.responseHeaders.add("Content-Type", if (isOllama) "application/x-ndjson" else "text/event-stream")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { it.write(replies.removeFirst().toByteArray()) }
        }
        start()
    }
    private val url = "http://127.0.0.1:${server.address.port}"
    private val scope = CoroutineScope(Dispatchers.Default)

    @AfterTest
    fun stop() {
        scope.cancel()
        server.stop(0)
    }

    // ── Claude ─────────────────────────────────────────────────────────────

    private fun claudeEvent(type: String, body: String) = "event: $type\ndata: {\"type\":\"$type\",$body}\n\n"

    /** Blocks are (type, the start of the block, its deltas). */
    private fun claudeReply(stopReason: String, vararg blocks: Pair<String, List<String>>) = buildString {
        append(claudeEvent("message_start", """"message":{"id":"msg_1","type":"message","role":"assistant","model":"m","content":[],"stop_reason":null,"usage":{"input_tokens":100,"output_tokens":1}}"""))
        blocks.forEachIndexed { index, (start, deltas) ->
            append(claudeEvent("content_block_start", """"index":$index,"content_block":$start"""))
            deltas.forEach { append(claudeEvent("content_block_delta", """"index":$index,"delta":$it""")) }
            append(claudeEvent("content_block_stop", """"index":$index"""))
        }
        append(claudeEvent("message_delta", """"delta":{"stop_reason":"$stopReason"},"usage":{"output_tokens":20}"""))
        append(claudeEvent("message_stop", """"x":0"""))
    }

    private fun thinking(signature: String, vararg text: String) =
        """{"type":"thinking","thinking":"","signature":""}""" to
            text.map { """{"type":"thinking_delta","thinking":"$it"}""" } +
            """{"type":"signature_delta","signature":"$signature"}"""

    private fun toolUse(name: String, id: String = "toolu_1") =
        """{"type":"tool_use","id":"$id","name":"$name","input":{}}""" to
            listOf("""{"type":"input_json_delta","partial_json":"{}"}""")

    private fun text(vararg text: String) =
        """{"type":"text","text":""}""" to text.map { """{"type":"text_delta","text":"$it"}""" }

    private fun claudeSession(
        model: String,
        thinking: Boolean,
        config: KoogConfig.Builder.() -> Unit = {},
        phases: PhaseRegistry.Builder.() -> Unit = onePhase,
    ): PhaseSession<Unit> {
        val context = context({ anthropic("key") { this.model = model; this.thinking = thinking } }, config, phases)
        return session(context, claudeClient(context.providerConfig as ProviderConfig.Anthropic, url))
    }

    @Test
    fun `Claude gets its signed thinking back after a tool has run`() = runTurns {
        replies += claudeReply("tool_use", thinking("sig-a", "I should ", "look."), toolUse("lookup"))
        replies += claudeReply("end_turn", text("It is ", "sunny."))
        val session = claudeSession("claude-sonnet-4-5", thinking = true)

        session.turn { send("Weather?") }

        assertNull(session.error.value)
        val (first, second) = requests
        assertEquals("enabled", first.obj("thinking").str("type"))
        assertEquals(4096, first.obj("thinking").getValue("budget_tokens").jsonPrimitive.int)
        assertEquals(8192, first.getValue("max_tokens").jsonPrimitive.int)
        assertEquals(
            listOf("thinking:I should look.:sig-a", "tool_use"),
            second.messages()[1].content().map { block ->
                if (block.str("type") == "thinking") "thinking:${block.str("thinking")}:${block.str("signature")}"
                else block.str("type")
            },
        )

        val reply = session.messages.value.last()
        assertEquals(
            listOf("Reasoning(I should look.)", "ToolCall(lookup)", "ToolResult(lookup done)", "Text(It is sunny.)"),
            reply.parts.map(::describe),
        )
        assertEquals(200, reply.metadata?.inputTokens)
        assertEquals(40, reply.metadata?.outputTokens)
        assertEquals("claude-sonnet-4-5", reply.metadata?.model)
        assertEquals(FinishReason.STOP, reply.metadata?.finishReason)
    }

    @Test
    fun `the next turn is sent without the thinking of the last one`() = runTurns {
        replies += claudeReply("end_turn", thinking("sig-a", "Hm."), text("Hi!"))
        replies += claudeReply("end_turn", thinking("sig-b", "Well."), text("Good."))
        val session = claudeSession("claude-sonnet-4-5", thinking = true)

        session.turn { send("Hello") }
        session.turn { send("How are you?") }

        assertNull(session.error.value)
        assertEquals(listOf("text"), requests[1].messages()[1].content().map { it.str("type") })
    }

    @Test
    fun `models that came out after koog work, and decide themselves how much to think`() = runTurns {
        replies += claudeReply("tool_use", thinking("sig-a", "Hm."), toolUse("lookup"))
        replies += claudeReply("end_turn", text("Sunny."))
        val session = claudeSession("claude-opus-4-8", thinking = true)

        session.turn { send("Weather?") }

        assertNull(session.error.value)
        assertEquals("claude-opus-4-8", requests[0].str("model"))
        assertEquals("""{"type":"adaptive","display":"summarized"}""", requests[0].obj("thinking").toString())
        assertTrue("additional_properties" !in requests[0], requests[0].keys.toString())
        assertEquals(listOf("thinking", "tool_use"), requests[1].messages()[1].content().map { it.str("type") })
    }

    @Test
    fun `thinking that the model hides is sent back, but not shown`() = runTurns {
        replies += claudeReply("tool_use", thinking("sig-a"), toolUse("lookup"))
        replies += claudeReply("end_turn", text("Sunny."))
        val session = claudeSession("claude-sonnet-5", thinking = false)

        session.turn { send("Weather?") }

        assertNull(session.error.value)
        assertTrue("thinking" !in requests[0])
        assertEquals("sig-a", requests[1].messages()[1].content().first().str("signature"))
        assertEquals(
            listOf("ToolCall(lookup)", "ToolResult(lookup done)", "Text(Sunny.)"),
            session.messages.value.last().parts.map(::describe),
        )
    }

    @Test
    fun `a phase change drops thinking that is tied to the old instructions`() = runTurns {
        replies += claudeReply("tool_use", thinking("sig-a", "Hm."), toolUse("transition_to_second"))
        replies += claudeReply("end_turn", text("Hello from the second phase."))
        val session = claudeSession("claude-opus-4-8", thinking = true) {
            phase("first", initial = true) {
                instructions { "First." }
                onCondition("always", "second")
            }
            phase("second") { instructions { "Second." } }
        }

        session.turn { send("Go") }

        assertNull(session.error.value)
        assertTrue(requests[1].messages().flatMap { it.content() }.none { it.str("type") == "thinking" })
    }

    @Test
    fun `a budget that leaves no room for the reply is reported`() {
        val error = runCatching {
            modelParams(null, ProviderConfig.Anthropic("key", maxTokens = 1000, thinking = true))
        }.exceptionOrNull()

        assertTrue("maxTokens (1000)" in error?.message.orEmpty(), error.toString())
    }

    @Test
    fun `only Claude up to 4_5 needs a thinking budget`() {
        val needsBudget = listOf(
            "claude-3-7-sonnet-20250219", "claude-3-5-haiku-latest", "claude-sonnet-4-0", "claude-sonnet-4-20250514",
            "claude-opus-4-1-20250805", "claude-sonnet-4-5", "claude-haiku-4-5-20251001", "claude-opus-4-5",
        )
        val decidesItself = listOf("claude-sonnet-4-6", "claude-opus-4-7", "claude-opus-4-8", "claude-sonnet-5", "claude-haiku-5-5", "claude-fable-5")

        assertEquals(needsBudget, (needsBudget + decidesItself).filter(::needsThinkingBudget))
    }

    @Test
    fun `llmParams reach the model`() = runTurns {
        replies += claudeReply("max_tokens", text("Once upon a"))
        val session = claudeSession("claude-sonnet-4-5", thinking = false, config = {
            llmParams {
                temperature = 0.2
                maxTokens = 50
                topK = 5
                stopSequences = listOf("END")
            }
        })

        session.turn { send("Tell me a story") }

        val request = requests.single()
        assertEquals("0.2", request.str("temperature"))
        assertEquals("50", request.str("max_tokens"))
        assertEquals("5", request.str("top_k"))
        assertEquals("""["END"]""", (request["stop_sequences"] ?: request["stop_sequence"]).toString())
        assertEquals(FinishReason.LENGTH, session.messages.value.last().metadata?.finishReason)
    }

    // ── DeepSeek and others like it ────────────────────────────────────────

    private fun chunks(finishReason: String, vararg deltas: String) = buildString {
        deltas.forEach { append("data: ${chunk("""{"index":0,"delta":$it,"finish_reason":null}""")}\n\n") }
        append("data: ${chunk("""{"index":0,"delta":{},"finish_reason":"$finishReason"}""")}\n\n")
        append("data: [DONE]\n\n")
    }

    private fun chunk(choice: String) =
        """{"id":"1","object":"chat.completion.chunk","created":1,"model":"deepseek","choices":[$choice]}"""

    private val deepSeekToolReply = chunks(
        "tool_calls",
        """{"role":"assistant","content":null,"reasoning_content":"I should "}""",
        """{"content":null,"reasoning_content":"look."}""",
        """{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"lookup","arguments":"{}"}}]}""",
    )

    private fun deepSeekSession(): PhaseSession<Unit> {
        val context = context({ openAI("key") { model = "deepseek-reasoner"; baseUrl = url } })
        return session(context, buildClientForProvider(context.providerConfig))
    }

    @Test
    fun `DeepSeek's reasoning is shown, and sent back in this turn and the next ones`() = runTurns {
        replies += deepSeekToolReply
        replies += chunks("stop", """{"content":null,"reasoning_content":"Easy."}""", """{"content":"Sunny."}""")
        replies += chunks("stop", """{"content":"You're welcome."}""")
        val session = deepSeekSession()

        session.turn { send("Weather?") }
        session.turn { send("Thanks") }

        assertNull(session.error.value)
        assertEquals(
            listOf(
                "Reasoning(I should look.)", "ToolCall(lookup)", "ToolResult(lookup done)",
                "Reasoning(Easy.)", "Text(Sunny.)",
            ),
            session.messages.value[1].parts.map(::describe),
        )
        fun sentReasoning(request: JsonObject) =
            request.messages().filter { it.str("role") == "assistant" }.map { it["reasoning_content"]?.jsonPrimitive?.content }
        assertEquals(listOf("I should look."), sentReasoning(requests[1]))
        assertEquals(listOf("I should look.", "Easy."), sentReasoning(requests[2]))
    }

    // ── Ollama ─────────────────────────────────────────────────────────────

    @Test
    fun `Ollama models think when asked to`() = runTurns {
        replies += """
            {"model":"deepseek-r1","message":{"role":"assistant","content":"","thinking":"Hm, "},"done":false}
            {"model":"deepseek-r1","message":{"role":"assistant","content":"","thinking":"easy."},"done":false}
            {"model":"deepseek-r1","message":{"role":"assistant","content":"Hi!"},"done":false}
            {"model":"deepseek-r1","message":{"role":"assistant","content":""},"done":true,"prompt_eval_count":7,"eval_count":3}
        """.trimIndent() + "\n"
        val context = context({ ollama("deepseek-r1") { baseUrl = url; thinking = true } })
        val session = session(context, buildClientForProvider(context.providerConfig))

        session.turn { send("Hello") }

        assertNull(session.error.value)
        assertEquals("true", requests.single().str("think"))
        assertEquals(listOf("Reasoning(Hm, easy.)", "Text(Hi!)"), session.messages.value.last().parts.map(::describe))
    }

    // ── Helpers ────────────────────────────────────────────────────────────

    private val onePhase: PhaseRegistry.Builder.() -> Unit = {
        phase("main", initial = true) {
            instructions { "Help." }
            tool(TestTool("lookup"))
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun context(
        provider: ProviderConfigBuilder.() -> Unit,
        config: KoogConfig.Builder.() -> Unit = {},
        phases: PhaseRegistry.Builder.() -> Unit = onePhase,
    ): KoogComposeContext<Unit> = koogCompose<Unit> {
        provider(provider)
        phases(phases)
        config {
            retry { maxAttempts = 1 }
            config()
        }
    } as KoogComposeContext<Unit>

    private fun session(context: KoogComposeContext<Unit>, client: LLMClient) =
        PhaseSession(context, MultiLLMPromptExecutor(listOf(client)), "session", scope = scope)

    private fun runTurns(block: suspend () -> Unit) = runBlocking { withTimeout(TURN_TIMEOUT) { block() } }

    private fun describe(part: MessagePart) = when (part) {
        is MessagePart.Text -> "Text(${part.text})"
        is MessagePart.Reasoning -> "Reasoning(${part.text})"
        is MessagePart.ToolCall -> "ToolCall(${part.toolName})"
        is MessagePart.ToolResult -> "ToolResult(${part.result})"
        else -> part.toString()
    }

    private fun JsonObject.str(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.obj(key: String) = getValue(key).jsonObject
    private fun JsonObject.messages() = getValue("messages").jsonArray.map { it.jsonObject }
    private fun JsonObject.content() = (getValue("content") as JsonArray).map { it.jsonObject }
}
