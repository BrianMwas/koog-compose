package io.github.koogcompose.device

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Intent
import android.location.LocationManager
import androidx.core.app.RemoteInput
import io.github.koogcompose.device.location.LocationTracker
import io.github.koogcompose.device.location.TrackPoint
import io.github.koogcompose.device.location.distanceMeters
import io.github.koogcompose.device.notification.SessionActionReceiver
import io.github.koogcompose.device.notification.SessionNotifications
import io.github.koogcompose.device.reminder.ReminderReceiver
import io.github.koogcompose.device.reminder.ReminderScheduler
import io.github.koogcompose.device.reminder.nextMorning
import io.github.koogcompose.session.KoogComposeContext
import io.github.koogcompose.session.PhaseSession
import io.github.koogcompose.session.koogCompose
import io.github.koogcompose.testing.fakePromptExecutor
import io.github.koogcompose.tool.PermissionLevel
import io.github.koogcompose.tool.SecureTool
import io.github.koogcompose.tool.ToolResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.time.ZoneOffset
import java.time.ZonedDateTime

@RunWith(RobolectricTestRunner::class)
class DeviceTest {

    private val app = RuntimeEnvironment.getApplication()
    private val scope = CoroutineScope(Dispatchers.Default)
    private val notifications = shadowOf(app.getSystemService(NotificationManager::class.java))

    // ── Tracking ──────────────────────────────────────────────────────────

    @Test
    fun `tracking without permission says what is missing`() {
        val error = LocationTracker(app).start(1_000)

        assertTrue(error, "permission" in error.orEmpty())
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test
    fun `tracking with location turned off says so`() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        shadowOf(app.getSystemService(LocationManager::class.java)).setLocationEnabled(false)

        val error = LocationTracker(app).start(1_000)

        assertTrue(error, "turned off" in error.orEmpty())
    }

    @Test
    fun `tracking starts the service and stopping returns the track`() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        shadowOf(app.getSystemService(LocationManager::class.java)).setLocationEnabled(true)
        val tracker = LocationTracker(app)

        assertNull(tracker.start(5_000))
        assertNotNull(shadowOf(app).nextStartedService)

        app.filesDir.resolve("koog_track.csv").writeText("1000,-1.0,36.0,5.0\n2000,-1.001,36.0,5.0\nhalf a li")
        val track = tracker.stop()
        assertEquals(2, track.size)
        assertEquals(111.0, track.distanceMeters(), 1.0)
    }

    @Test
    fun `an empty track has no length`() {
        assertEquals(0.0, emptyList<TrackPoint>().distanceMeters(), 0.0)
    }

    // ── Reminders ─────────────────────────────────────────────────────────

    private val alarms get() = shadowOf(app.getSystemService(AlarmManager::class.java)).scheduledAlarms

    @Test
    fun `a reminder is shown when its alarm fires`() {
        ReminderScheduler(app).schedule("recovery", 5_000, "Recover", "Stretch")
        val alarm = alarms.single()
        assertEquals(5_000L, alarm.triggerAtMs)

        ReminderReceiver().onReceive(app, shadowOf(alarm.operation!!).savedIntent)

        val posted = notifications.allNotifications.single()
        assertEquals("Recover", posted.extras.getString("android.title"))
        assertEquals("Stretch", posted.extras.getString("android.text"))
    }

    @Test
    fun `reminders are set again after a reboot, unless cancelled`() {
        val scheduler = ReminderScheduler(app)
        scheduler.schedule("a", 5_000, "A", "a")
        scheduler.schedule("b", 6_000, "B", "b")
        scheduler.cancel("b")
        val alarmManager = app.getSystemService(AlarmManager::class.java)
        alarms.toList().forEach { alarmManager.cancel(it.operation!!) }

        ReminderReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))

        assertEquals(listOf(5_000L), alarms.map { it.triggerAtMs })
    }

    @Test
    fun `next morning is tomorrow, even just after midnight`() {
        val now = ZonedDateTime.of(2026, 3, 10, 0, 30, 0, 0, ZoneOffset.UTC)

        val next = nextMorning(now.toInstant().toEpochMilli(), 8, zone = ZoneOffset.UTC)

        assertEquals(now.plusDays(1).withHour(8).withMinute(0).toInstant().toEpochMilli(), next)
    }

    // ── Notifications ─────────────────────────────────────────────────────

    private class Pay(override val permissionLevel: PermissionLevel) : SecureTool {
        @Volatile
        var runs = 0
        override val name = "Pay"
        override val description = "Pays"
        override suspend fun execute(args: JsonObject): ToolResult {
            runs++
            return ToolResult.Success("paid")
        }
    }

    private fun session(tool: Pay): PhaseSession<Unit> {
        val definition = koogCompose<Unit> {
            provider { ollama(model = "test") }
            phases { phase("main", initial = true) { instructions { "Help." }; tool(tool) } }
        }
        val model = fakePromptExecutor {
            on("Pay Ana") { callTool("Pay"); respondWith("Done.") }
            on("Thanks") { respondWith("Any time.") }
        }
        return PhaseSession(definition as KoogComposeContext<Unit>, model, sessionId = "s", scope = scope)
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!condition()) {
            assertTrue("Timed out waiting for $what", System.currentTimeMillis() < end)
            Thread.sleep(10)
            shadowOf(android.os.Looper.getMainLooper()).idle()
        }
    }

    private fun titled(text: String) =
        notifications.allNotifications.firstOrNull { text in it.extras.getString("android.title").orEmpty() }

    @Test
    fun `a tool can be approved from the notification, then the reply answered`() {
        val tool = Pay(PermissionLevel.SENSITIVE)
        val session = session(tool)
        val job = SessionNotifications(app, "Coach", isAppVisible = { false }).watch(session, scope)

        session.send("Pay Ana")
        waitFor("the approval") { titled("approval") != null }
        val approve = titled("approval")!!.actions.single { it.title == "Approve" }
        SessionActionReceiver().onReceive(app, shadowOf(approve.actionIntent).savedIntent)

        waitFor("the tool") { tool.runs == 1 }
        waitFor("the reply") { titled("Coach")?.actions?.any { it.title == "Reply" } == true }
        val reply = titled("Coach")!!.actions.single { it.title == "Reply" }
        val intent = Intent(shadowOf(reply.actionIntent).savedIntent)
        RemoteInput.addResultsToIntent(
            arrayOf(RemoteInput.Builder("reply").build()),
            intent,
            android.os.Bundle().apply { putCharSequence("reply", "Thanks") },
        )
        SessionActionReceiver().onReceive(app, intent)

        waitFor("the answer") { session.lastResponse.value == "Any time." }
        job.cancel()
        scope.cancel()
    }

    @Test
    fun `a critical tool can only be denied from the notification`() {
        val tool = Pay(PermissionLevel.CRITICAL)
        val session = session(tool)
        SessionNotifications(app, "Coach", isAppVisible = { false }).watch(session, scope)

        session.send("Pay Ana")
        waitFor("the approval") { titled("approval") != null }
        val deny = titled("approval")!!.actions.single()
        assertEquals("Deny", deny.title)
        SessionActionReceiver().onReceive(app, shadowOf(deny.actionIntent).savedIntent)

        waitFor("the reply") { !session.isRunning.value }
        assertEquals(0, tool.runs)
        scope.cancel()
    }

    @Test
    fun `nothing is posted while the app is on screen`() {
        val session = session(Pay(PermissionLevel.SENSITIVE))
        SessionNotifications(app, "Coach", isAppVisible = { true }).watch(session, scope)

        session.send("Pay Ana")
        waitFor("the approval") { session.permissionManager.pendingConfirmation.value != null }
        Thread.sleep(100)

        assertTrue(notifications.allNotifications.isEmpty())
        scope.cancel()
    }
}
