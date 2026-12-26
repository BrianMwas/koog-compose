package io.github.koogcompose.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals

class TurnQueueTest {

    @Test
    fun `runs one at a time and in order`() = runTest {
        val queue = TurnQueue(CoroutineScope(Dispatchers.Default))
        val finished = MutableStateFlow<List<Int>>(emptyList())
        var running = 0
        var mostAtOnce = 0

        repeat(200) { turn ->
            queue.submit {
                running++
                mostAtOnce = maxOf(mostAtOnce, running)
                yield()
                running--
                finished.update { it + turn }
            }
        }

        assertEquals((0 until 200).toList(), finished.first { it.size == 200 })
        assertEquals(1, mostAtOnce)
    }

    @Test
    fun `never overlaps when submitted from several threads`() = runTest {
        val queue = TurnQueue(CoroutineScope(Dispatchers.Default))
        val finished = MutableStateFlow(0)
        var running = 0
        var mostAtOnce = 0

        List(8) {
            launch(Dispatchers.Default) {
                repeat(50) {
                    queue.submit {
                        running++
                        mostAtOnce = maxOf(mostAtOnce, running)
                        yield()
                        running--
                        finished.update { it + 1 }
                    }
                }
            }
        }.joinAll()

        finished.first { it == 400 }
        assertEquals(1, mostAtOnce)
    }

    @Test
    fun `can cancel what came before`() = runTest {
        val queue = TurnQueue(backgroundScope)
        val isRunning = CompletableDeferred<Unit>()
        val finished = MutableStateFlow<List<String>>(emptyList())
        queue.submit {
            isRunning.complete(Unit)
            awaitCancellation()
        }
        queue.submit { finished.update { it + "waiting" } }
        isRunning.await()

        queue.submit(cancelEarlier = true) { finished.update { it + "last" } }

        assertEquals(listOf("last"), finished.first { it.isNotEmpty() })
    }
}
