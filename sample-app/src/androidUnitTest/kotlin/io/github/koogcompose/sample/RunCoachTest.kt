package io.github.koogcompose.sample

import android.Manifest
import android.app.AlarmManager
import android.location.LocationManager
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import io.github.koogcompose.device.background.KoogCoroutineWorker
import io.github.koogcompose.provider.ProviderConfig
import io.github.koogcompose.session.PhaseSession
import io.github.koogcompose.testing.fakePromptExecutor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A run from start to finish, with a scripted model in place of a real one. */
@RunWith(RobolectricTestRunner::class)
class RunCoachTest {

    private val app = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(Dispatchers.Default)

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        shadowOf(app.getSystemService(LocationManager::class.java)).setLocationEnabled(true)
    }

    @After
    fun tearDown() = scope.cancel()

    private fun session(): PhaseSession<RunState> {
        val definition = buildRunCoachContext(app, ProviderConfig.Ollama(model = "test"))
        val model = fakePromptExecutor {
            on("I'm Ana, ready") {
                callTool("StartGPSTracker", buildJsonObject { put("runnerName", "Ana"); put("intervalSeconds", "5") })
                transitionTo("running")
                respondWith("Recording.")
            }
            on("Check in every 2 minutes") {
                callTool("CheckInReminder", buildJsonObject { put("everyMinutes", 2) })
                respondWith("Will do.")
            }
            on("I'm done") {
                callTool("StopGPSTracker")
                transitionTo("finished")
                respondWith("Well done.")
            }
            on("Remind me at 7") {
                callTool("ScheduleRecoveryReminder", buildJsonObject { put("hour", 7) })
                respondWith("Set.")
            }
        }
        return PhaseSession(definition, model, sessionId = "test", scope = scope)
    }

    /** Sends a message and approves whatever asks for it. */
    private suspend fun PhaseSession<RunState>.say(message: String) {
        val approvals = scope.launch {
            permissionManager.pendingConfirmation.collect { it?.let { request -> permissionManager.onUserConfirmed(request) } }
        }
        send(message)
        withTimeout(20_000) { awaitTurns() }
        approvals.cancel()
        assertNull(error.value)
    }

    private fun checkIns() = WorkManager.getInstance(app).getWorkInfosForUniqueWork("run_coach_check_in").get()

    @Test
    fun `a run is recorded, checked on, finished and followed by a reminder`() = runBlocking {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        val session = session()
        val state = session.appState!!

        session.say("I'm Ana, ready")
        assertTrue(state.value.isRunning)
        assertEquals("Ana", state.value.runnerName)
        assertEquals("running", session.currentPhase.value)
        assertNotNull(shadowOf(app).nextStartedService)

        session.say("Check in every 2 minutes")
        assertEquals(2, state.value.checkInEveryMinutes)
        assertEquals(listOf(WorkInfo.State.ENQUEUED), checkIns().map { it.state })

        // What the tracking service would have written meanwhile.
        val start = state.value.startedAtMs!!
        app.filesDir.resolve("koog_track.csv")
            .writeText("${start + 1_000},-1.0,36.0,5.0\n${start + 6_000},-1.001,36.0,5.0\n")

        session.say("I'm done")
        assertFalse(state.value.isRunning)
        assertEquals(111, state.value.distanceMeters)
        assertEquals(listOf(1L, 6L), state.value.trace.map { it.seconds })
        assertEquals("finished", session.currentPhase.value)
        assertTrue(checkIns().all { it.state == WorkInfo.State.CANCELLED })

        session.say("Remind me at 7")
        val alarm = shadowOf(app.getSystemService(AlarmManager::class.java)).scheduledAlarms.single()
        assertEquals(state.value.recoveryReminderAtMs, alarm.triggerAtMs)
    }

    @Test
    fun `without location permission the run doesn't start`() = runBlocking {
        val session = session()

        session.say("I'm Ana, ready")

        assertFalse(session.appState!!.value.isRunning)
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test
    fun `a check-in schedules the next one, even when the app was ended`() = runBlocking {
        val worker = TestListenableWorkerBuilder<RunCheckInWorker>(app)
            .setInputData(androidx.work.Data.Builder().putString(KoogCoroutineWorker.KEY_JOB_ID, "x").build())
            .build()

        assertEquals(ListenableWorker.Result.success(), worker.doWork())

        assertEquals(listOf(WorkInfo.State.ENQUEUED), checkIns().map { it.state })
        assertEquals(1, shadowOf(app.getSystemService(AlarmManager::class.java)).scheduledAlarms.size)
    }
}
