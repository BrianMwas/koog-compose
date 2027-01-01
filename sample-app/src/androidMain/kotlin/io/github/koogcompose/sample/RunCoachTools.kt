package io.github.koogcompose.sample

import android.content.Context
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.koogcompose.device.background.KoogCoroutineWorker
import io.github.koogcompose.device.location.LocationTracker
import io.github.koogcompose.device.location.TrackPoint
import io.github.koogcompose.device.location.distanceMeters
import io.github.koogcompose.device.reminder.ReminderScheduler
import io.github.koogcompose.device.reminder.nextMorning
import io.github.koogcompose.session.KoogStateStore
import io.github.koogcompose.tool.PermissionLevel
import io.github.koogcompose.tool.StatefulTool
import io.github.koogcompose.tool.ToolResult
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

@Serializable
data class RunState(
    val runnerName: String = "",
    val isRunning: Boolean = false,
    val startedAtMs: Long? = null,
    val checkInEveryMinutes: Int? = null,
    val trace: List<RunFix> = emptyList(),
    val distanceMeters: Int = 0,
    val recoveryReminderAtMs: Long? = null,
    val isFinished: Boolean = false,
)

/** One recorded position, [seconds] after the start of the run. */
@Serializable
data class RunFix(val latitude: Double, val longitude: Double, val seconds: Long)

private fun schema(vararg parameters: Pair<String, String>): JsonObject = buildJsonObject {
    put("type", "object")
    putJsonObject("properties") {
        parameters.forEach { (name, type) -> putJsonObject(name) { put("type", type) } }
    }
}

// Models sometimes send numbers as strings.
private fun JsonObject.text(name: String): String? = this[name]?.jsonPrimitive?.content
private fun JsonObject.int(name: String): Int? = text(name)?.toDoubleOrNull()?.toInt()

class StartGPSTrackerTool(
    private val tracker: LocationTracker,
    override val stateStore: KoogStateStore<RunState>,
) : StatefulTool<RunState>() {
    override val name = "StartGPSTracker"
    override val description = "Starts recording the runner's route, also while the app is in the background."
    override val permissionLevel = PermissionLevel.SENSITIVE
    override val parametersSchema = schema("runnerName" to "string", "intervalSeconds" to "integer")

    override fun confirmationMessage(args: JsonObject): String = "Record your route until you finish the run?"

    override suspend fun executeInternal(args: JsonObject): ToolResult {
        val seconds = (args.int("intervalSeconds") ?: 10).coerceIn(1, 600)
        // Says so when the permission is missing or location is turned off.
        tracker.start(seconds * 1_000L)?.let { return ToolResult.Failure(it) }
        stateStore.update {
            RunState(
                runnerName = args.text("runnerName") ?: it.runnerName,
                isRunning = true,
                startedAtMs = System.currentTimeMillis(),
            )
        }
        return ToolResult.Success("Recording the route, one position every $seconds seconds.")
    }
}

class CheckInReminderTool(
    private val context: Context,
    override val stateStore: KoogStateStore<RunState>,
) : StatefulTool<RunState>() {
    override val name = "CheckInReminder"
    override val description = "Checks in with the runner every few minutes until the run is stopped."
    override val permissionLevel = PermissionLevel.SAFE
    override val parametersSchema = schema("everyMinutes" to "integer")

    override suspend fun executeInternal(args: JsonObject): ToolResult {
        val minutes = (args.int("everyMinutes") ?: 5).coerceIn(1, 120)
        RunCheckInWorker.schedule(context, minutes, ExistingWorkPolicy.REPLACE)
        stateStore.update { it.copy(checkInEveryMinutes = minutes) }
        return ToolResult.Success("I'll check in every $minutes minutes.")
    }
}

class StopGPSTrackerTool(
    private val context: Context,
    private val tracker: LocationTracker,
    override val stateStore: KoogStateStore<RunState>,
) : StatefulTool<RunState>() {
    override val name = "StopGPSTracker"
    override val description = "Stops recording and the check-ins, and returns the complete route."
    override val permissionLevel = PermissionLevel.SAFE

    override suspend fun executeInternal(args: JsonObject): ToolResult {
        val points = tracker.stop()
        RunCheckInWorker.cancel(context)
        val start = stateStore.current.startedAtMs ?: points.firstOrNull()?.timestampMs ?: 0
        val trace = points.map { it.toFix(start) }
        val meters = points.distanceMeters().roundToInt()
        stateStore.update {
            it.copy(isRunning = false, isFinished = true, checkInEveryMinutes = null, trace = trace, distanceMeters = meters)
        }
        if (trace.isEmpty()) {
            return ToolResult.Failure("The run is stopped, but GPS didn't deliver any position, so there is no route.")
        }
        val route = trace.joinToString("\n") { "${it.seconds},${it.latitude},${it.longitude}" }
        return ToolResult.Success("Distance: $meters m. Route as seconds,latitude,longitude:\n$route")
    }

    private fun TrackPoint.toFix(startedAtMs: Long) =
        RunFix(latitude, longitude, (timestampMs - startedAtMs).coerceAtLeast(0) / 1_000)
}

class ScheduleRecoveryReminderTool(
    private val reminders: ReminderScheduler,
    override val stateStore: KoogStateStore<RunState>,
) : StatefulTool<RunState>() {
    override val name = "ScheduleRecoveryReminder"
    override val description = "Reminds the runner tomorrow morning to stretch and recover. hour is 0 to 23."
    override val permissionLevel = PermissionLevel.SAFE
    override val parametersSchema = schema("hour" to "integer")

    override suspend fun executeInternal(args: JsonObject): ToolResult {
        val hour = (args.int("hour") ?: 8).coerceIn(0, 23)
        val at = nextMorning(System.currentTimeMillis(), hour)
        reminders.schedule(
            id = "recovery",
            atMillis = at,
            title = "Recovery time",
            text = "Stretch, drink water and take it easy today.",
        )
        stateStore.update { it.copy(recoveryReminderAtMs = at) }
        return ToolResult.Success("Reminder set for tomorrow at $hour:00.")
    }
}

/**
 * Has the coach check in, and schedules the next check-in. A chain of one-time jobs, because WorkManager
 * runs periodic ones at most every 15 minutes.
 */
class RunCheckInWorker(
    appContext: Context,
    params: WorkerParameters,
) : KoogCoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val minutes = inputData.getInt(KEY_MINUTES, 5)
        // First, so that a check-in that fails doesn't end the chain.
        schedule(applicationContext, minutes, ExistingWorkPolicy.APPEND_OR_REPLACE)

        val session = RunCoach.currentSession
        if (session == null) {
            // The system ended the app. Without the model's settings, all we can do is nudge.
            ReminderScheduler(applicationContext).schedule(
                id = "check-in",
                atMillis = System.currentTimeMillis(),
                title = "How is your run?",
                text = "Open Run Coach to check in.",
            )
        } else {
            session.resumeAt("running", session.sessionId, "Automatic check-in: how is my run going?")
            // The system may end the process as soon as this returns.
            session.awaitTurns()
        }
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "run_coach_check_in"
        private const val KEY_MINUTES = "minutes"

        fun schedule(context: Context, minutes: Int, policy: ExistingWorkPolicy) {
            val request = OneTimeWorkRequestBuilder<RunCheckInWorker>()
                .setInitialDelay(minutes.toLong(), TimeUnit.MINUTES)
                .setInputData(Data.Builder().putString(KEY_JOB_ID, WORK_NAME).putInt(KEY_MINUTES, minutes).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, policy, request)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        }
    }
}
