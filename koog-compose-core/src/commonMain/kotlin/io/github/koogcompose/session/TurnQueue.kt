package io.github.koogcompose.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch

/**
 * Runs a session's turns one at a time, in the order they were submitted.
 *
 * Two overlapping turns would each load the same history, and the later save would drop the other's
 * messages.
 */
internal class TurnQueue(private val scope: CoroutineScope) {

    private val jobs = MutableStateFlow<List<Job>>(emptyList())

    /**
     * Queues [block] and returns immediately.
     *
     * @param cancelEarlier Cancels everything submitted before, including a turn that is running.
     * @param onDropped Called instead of [block], when it is cancelled before its turn comes.
     */
    fun submit(cancelEarlier: Boolean = false, onDropped: () -> Unit = {}, block: suspend () -> Unit) {
        val earlier = CompletableDeferred<List<Job>>()
        val hasStarted = MutableStateFlow(false)
        val job = scope.launch {
            earlier.await().joinAll()
            hasStarted.value = true
            block()
        }
        job.invokeOnCompletion { if (!hasStarted.value) onDropped() }
        val ahead = jobs.getAndUpdate { all -> all.filterNot { it.isCompleted } + job }
        if (cancelEarlier) ahead.forEach { it.cancel() }
        earlier.complete(ahead)
    }

    /** Waits for everything that was submitted until now. */
    suspend fun join() = jobs.value.joinAll()
}
