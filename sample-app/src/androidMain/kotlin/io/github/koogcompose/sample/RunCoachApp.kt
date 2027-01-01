package io.github.koogcompose.sample

import android.Manifest
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.koogcompose.device.location.GetCurrentLocationTool
import io.github.koogcompose.device.location.LocationTracker
import io.github.koogcompose.device.notification.SessionNotifications
import io.github.koogcompose.device.reminder.ReminderScheduler
import io.github.koogcompose.provider.ProviderConfig
import io.github.koogcompose.session.KoogComposeContext
import io.github.koogcompose.session.PhaseSession
import io.github.koogcompose.session.koogCompose
import io.github.koogcompose.session.room.KoogRoomSession
import io.github.koogcompose.session.room.getDatabaseBuilder
import io.github.koogcompose.ui.components.ChatInputBar
import io.github.koogcompose.ui.components.ChatMessageList
import io.github.koogcompose.ui.confirmation.ConfirmationObserver
import io.github.koogcompose.ui.confirmation.rememberDialogConfirmationHandler
import io.github.koogcompose.ui.state.rememberChatState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlin.time.Duration.Companion.seconds

/**
 * Run Coach: the agent works while you're not looking at it.
 *
 * It records your route with GPS in the background, checks in every few minutes, asks for approval
 * and answers you from the notification shade, and reminds you to recover the next morning.
 * The conversation and the run are saved, so both are there when you come back.
 *
 * Android only, because it uses `koog-compose-device`.
 */

// ── Agent Definition ─────────────────────────────────────────────────────────

fun buildRunCoachContext(
    context: Context,
    providerConfig: ProviderConfig,
): KoogComposeContext<RunState> {
    val result = koogCompose<RunState> {
        provider { use(providerConfig) }

        // With a serializer, the state is saved with the session.
        initialState(RunState.serializer()) { RunState() }

        val tracker = LocationTracker(context)
        val getLocation = GetCurrentLocationTool(context, cacheTtl = 30.seconds)
        val startTracker = StartGPSTrackerTool(tracker, stateStore)
        val checkIn = CheckInReminderTool(context.applicationContext, stateStore)
        val stopTracker = StopGPSTrackerTool(context.applicationContext, tracker, stateStore)
        val recovery = ScheduleRecoveryReminderTool(ReminderScheduler(context), stateStore)

        phases {
            phase("ready", initial = true) {
                instructions {
                    """
                    You are a running coach. Ask the runner their name. When they are ready, use
                    ${startTracker.ref} to record the route, then move to the running phase.
                    Use ${getLocation.ref} only if they ask where they are.
                    If a tool fails, tell the runner why and what they can do.
                    """.trimIndent()
                }
                tool(getLocation)
                tool(startTracker)
                onCondition("the route is being recorded", "running")
            }

            phase("running") {
                instructions {
                    """
                    ${stateStore.current.runnerName}'s run is in progress. Use ${checkIn.ref} once,
                    with the interval they want. Keep your messages short and encouraging.
                    When they say they are done, use ${stopTracker.ref} and move to the finished phase.
                    """.trimIndent()
                }
                tool(checkIn)
                tool(stopTracker)
                onCondition("the run is stopped", "finished")
            }

            phase("finished") {
                instructions {
                    """
                    Congratulate ${stateStore.current.runnerName}. The run was
                    ${stateStore.current.distanceMeters} metres. Offer to set a recovery reminder for
                    tomorrow morning with ${recovery.ref}.
                    """.trimIndent()
                }
                tool(recovery)
                onCondition("they want to run again", "ready")
            }
        }
    }

    return result as KoogComposeContext<RunState>
}

// ── The session ──────────────────────────────────────────────────────────────

/** Whether the app is on screen. Set by [MainActivity]. */
object AppVisibility {
    @Volatile
    var isVisible: Boolean = false
}

/** Holds the session outside of the UI, so that it goes on while the app is in the background. */
object RunCoach {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var provider: ProviderConfig? = null
    private var notifications: Job? = null

    var currentSession: PhaseSession<RunState>? = null
        private set

    @Synchronized
    fun session(context: Context, providerConfig: ProviderConfig): PhaseSession<RunState> {
        currentSession?.takeIf { provider == providerConfig }?.let { return it }
        currentSession?.cancel()
        notifications?.cancel()

        val appContext = context.applicationContext
        val definition = buildRunCoachContext(appContext, providerConfig)
        val session = PhaseSession(
            context = definition,
            executor = definition.createExecutor(),
            sessionId = "run_coach",
            store = store ?: KoogRoomSession.create<RunState>(getDatabaseBuilder(appContext)).also { store = it },
            scope = scope,
        )
        notifications = SessionNotifications(appContext, "Run Coach", isAppVisible = { AppVisibility.isVisible })
            .watch(session, scope)
        provider = providerConfig
        currentSession = session
        return session
    }

    // One database per process.
    private var store: io.github.koogcompose.session.SessionStore? = null
}

// ── UI ───────────────────────────────────────────────────────────────────────

private val permissions = listOf(
    Manifest.permission.ACCESS_FINE_LOCATION,
    Manifest.permission.ACCESS_COARSE_LOCATION,
    Manifest.permission.POST_NOTIFICATIONS,
)

@Composable
fun RunCoachApp(
    activityResults: KoogActivityResultRegistry,
    modifier: Modifier = Modifier,
    providerConfig: ProviderConfig = ProviderConfig.Ollama(model = "llama3.2"),
) {
    val context = LocalContext.current

    var isLocationDenied by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        val results = activityResults.requestPermissions(permissions)
        isLocationDenied = results[Manifest.permission.ACCESS_FINE_LOCATION] != true &&
            results[Manifest.permission.ACCESS_COARSE_LOCATION] != true
    }

    val session = remember(providerConfig) { RunCoach.session(context, providerConfig) }
    val chatState = rememberChatState(handle = session, context = session.context)
    val state by requireNotNull(session.appState).collectAsState()

    ConfirmationObserver(chatState = chatState, handler = rememberDialogConfirmationHandler())

    Scaffold(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding(),
        topBar = { RunCoachTopBar(state, isLocationDenied) },
        bottomBar = {
            ChatInputBar(
                chatState = chatState,
                placeholder = "Say you're ready to run...",
            )
        },
    ) { innerPadding ->
        ChatMessageList(
            chatState = chatState,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        )
    }
}

@Composable
private fun RunCoachTopBar(state: RunState, isLocationDenied: Boolean) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(8.dp),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                text = when {
                    state.isRunning -> "🏃 Run in progress"
                    state.isFinished -> "🏁 Run finished: ${state.distanceMeters} m"
                    else -> "🏃 Run Coach"
                },
                style = MaterialTheme.typography.titleMedium,
            )
            if (isLocationDenied) {
                Text(
                    text = "⚠️ Location permission not granted. The coach can chat, but can't record a route.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            state.checkInEveryMinutes?.let {
                Text("Check-in every $it minutes", style = MaterialTheme.typography.labelSmall)
            }
            if (state.recoveryReminderAtMs != null) {
                Text("Recovery reminder set for tomorrow", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}
