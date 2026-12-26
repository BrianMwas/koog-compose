package io.github.koogcompose.ui.state

import io.github.koogcompose.event.KoogEvent
import io.github.koogcompose.session.AIResponseChunk
import io.github.koogcompose.session.AgentActivity
import io.github.koogcompose.session.KoogComposeContext
import io.github.koogcompose.session.KoogSessionHandle
import io.github.koogcompose.session.MessageRole
import io.github.koogcompose.session.MessageState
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
        val sent = mutableListOf<String>()

        override fun send(userMessage: String) { sent += userMessage }
        override fun cancel() = show(AgentActivity.Idle)
        override fun reset() = show(AgentActivity.Idle)

        fun show(value: AgentActivity) {
            activity.value = value
            isRunning.value = value.isRunning
        }

        fun start(text: String) {
            show(AgentActivity.Thinking)
            events.tryEmit(KoogEvent.TurnStarted(0, "1", "main", "", text, 0))
        }

        fun reply(text: String, passIndex: Int = 0) {
            events.tryEmit(KoogEvent.ProviderChunkReceived(0, "1", "main", passIndex, AIResponseChunk.TextDelta(text)))
        }

        fun complete(text: String) {
            events.tryEmit(KoogEvent.TurnCompleted(0, "1", "main", "", emptyList()))
            show(AgentActivity.Completed(text))
        }

        fun fail(message: String) {
            events.tryEmit(KoogEvent.TurnFailed(0, "1", "main", message))
            show(AgentActivity.Failed(IllegalStateException(message)))
        }
    }

    private val handle = FakeHandle()

    private fun TestScope.chat() = HandleBackedChatSession(
        handle = handle,
        scope = backgroundScope,
        initialContext = KoogComposeContext<Unit> { provider { ollama(model = "test") } },
    )

    private fun TestScope.shown(chat: HandleBackedChatSession): List<String> {
        runCurrent()
        return chat.state.value.messages.map {
            (if (it.role == MessageRole.USER) "user" else it.state.name.lowercase()) + ": " + it.content
        }
    }

    @Test
    fun `a reply grows while it streams`() = runTest {
        val chat = chat()
        chat.send("Hi")
        handle.start("Hi")
        handle.reply("Let me ")
        handle.reply("check.")

        assertEquals(listOf("user: Hi", "streaming: Let me check."), shown(chat))
        assertEquals(true, chat.state.value.isStreaming)

        handle.reply("Done.", passIndex = 1)
        handle.complete("Done.")

        assertEquals(listOf("user: Hi", "complete: Let me check.\n\nDone."), shown(chat))
        assertEquals(false, chat.state.value.isStreaming)
    }

    @Test
    fun `turns that end before the UI has looked still get a reply each`() = runTest {
        val chat = chat()
        chat.send("one")
        chat.send("two")
        chat.send("two")
        for (text in listOf("one", "two", "two")) {
            handle.start(text)
            handle.reply("ok")
            handle.complete("ok")
        }

        assertEquals(
            listOf("user: one", "complete: ok", "user: two", "complete: ok", "user: two", "complete: ok"),
            shown(chat),
        )
        assertEquals(6, chat.state.value.messages.distinctBy { it.id }.size)
    }

    @Test
    fun `a turn that the app started has a reply but no question`() = runTest {
        val chat = chat()
        handle.start("")
        handle.reply("Time to stretch!")
        handle.complete("Time to stretch!")

        assertEquals(listOf("complete: Time to stretch!"), shown(chat))
    }

    @Test
    fun `a failed turn is marked and shows its error`() = runTest {
        val chat = chat()
        chat.send("Hi")
        handle.start("Hi")
        handle.fail("offline")

        assertEquals(listOf("user: Hi", "error: "), shown(chat))
        assertEquals("offline", chat.state.value.error)
    }

    @Test
    fun `stopping keeps what was said so far`() = runTest {
        val chat = chat()
        chat.send("Tell me a story")
        handle.start("Tell me a story")
        handle.reply("Once upon")
        runCurrent()

        chat.cancel()

        assertEquals(listOf("user: Tell me a story", "complete: Once upon"), shown(chat))
        assertEquals(false, chat.state.value.isStreaming)
    }

    @Test
    fun `stopping before anything was said leaves no empty reply`() = runTest {
        val chat = chat()
        chat.send("Hi")
        handle.start("Hi")
        runCurrent()

        chat.cancel()

        assertEquals(listOf("user: Hi"), shown(chat))
    }
}
