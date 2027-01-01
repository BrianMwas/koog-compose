package io.github.koogcompose.ui.state

import io.github.koogcompose.event.KoogEvent
import io.github.koogcompose.session.AgentActivity
import io.github.koogcompose.session.Attachment
import io.github.koogcompose.session.ChatMessage
import io.github.koogcompose.session.FinishReason
import io.github.koogcompose.session.KoogComposeContext
import io.github.koogcompose.session.KoogSessionHandle
import io.github.koogcompose.session.MessagePart
import io.github.koogcompose.session.MessageRole
import io.github.koogcompose.session.isRunning
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class HandleBackedChatSessionTest {

    private class FakeHandle : KoogSessionHandle {
        override val sessionId = "session"
        override val activity = MutableStateFlow<AgentActivity>(AgentActivity.Idle)
        override val activityDetail = MutableStateFlow("")
        override val isRunning = MutableStateFlow(false)
        override val error = MutableStateFlow<Throwable?>(null)
        override val responseStream = emptyFlow<String>()
        override val events = MutableSharedFlow<KoogEvent>(extraBufferCapacity = 100)
        override val messages = MutableStateFlow<List<ChatMessage>>(emptyList())
        override val inProgressMessage = MutableStateFlow<ChatMessage?>(null)
        override var onFinish: ((FinishReason, ChatMessage?) -> Unit)? = null
        val calls = mutableListOf<String>()

        override fun send(userMessage: String) {
            calls += "send $userMessage"
            messages.value += message("m${messages.value.size}", MessageRole.USER, userMessage)
        }

        override fun cancel() { calls += "cancel" }
        override fun regenerate() { calls += "regenerate" }
        override fun reset() {
            calls += "reset"
            messages.value = emptyList()
        }

        fun show(value: AgentActivity, detail: String = "") {
            activityDetail.value = detail
            activity.value = value
            isRunning.value = value.isRunning
        }
    }

    private companion object {
        fun message(id: String, role: MessageRole, text: String) =
            ChatMessage(id, role, listOf(MessagePart.Text(text)), createdAt = 1)
    }

    private val handle = FakeHandle()

    private fun TestScope.chat() = HandleBackedChatSession(
        handle = handle,
        scope = backgroundScope,
        initialContext = KoogComposeContext<Unit> { provider { ollama(model = "test") } },
    )

    @Test
    fun `it shows the conversation of the handle`() = runTest {
        val chat = chat()
        handle.messages.value = listOf(message("1", MessageRole.ASSISTANT, "Welcome back"))
        runCurrent()

        assertEquals(handle.messages.value, chat.state.value.messages)
    }

    @Test
    fun `the buttons go to the handle`() = runTest {
        val chat = chat()

        chat.send("Hi")
        chat.cancel()
        chat.regenerate()
        chat.clearHistory()
        runCurrent()

        assertEquals(listOf("send Hi", "cancel", "regenerate", "reset"), handle.calls)
        assertEquals(emptyList(), chat.state.value.messages)
    }

    @Test
    fun `attachments stay visible on the message they were sent with`() = runTest {
        val chat = chat()
        val photo = Attachment.Image("content://photos/1", "Photo")

        chat.send("Look", listOf(photo))
        chat.send("And now?")
        runCurrent()

        assertEquals(
            listOf(listOf<Attachment>(photo), emptyList()),
            chat.state.value.messages.map { it.attachments },
        )
    }

    @Test
    fun `the state follows the activity`() = runTest {
        val chat = chat()

        handle.show(AgentActivity.Thinking, "Once upon")
        runCurrent()
        assertEquals(true, chat.state.value.isStreaming)
        assertEquals("Once upon", chat.state.value.streamingContent)

        handle.show(AgentActivity.Failed(IllegalStateException("offline")))
        runCurrent()
        assertEquals(false, chat.state.value.isStreaming)
        assertEquals("offline", chat.state.value.error)
    }
}
