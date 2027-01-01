package io.github.koogcompose.sample

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.koogcompose.session.KoogComposeContext
import io.github.koogcompose.session.KoogDefinition
import io.github.koogcompose.session.KoogStateStore
import io.github.koogcompose.session.PhaseSession
import io.github.koogcompose.session.koogCompose
import io.github.koogcompose.tool.PermissionLevel
import io.github.koogcompose.tool.StatefulTool
import io.github.koogcompose.tool.ToolResult
import io.github.koogcompose.ui.components.ChatInputBar
import io.github.koogcompose.ui.components.ChatMessageList
import io.github.koogcompose.ui.state.ChatState
import io.github.koogcompose.ui.state.rememberChatState
import io.github.koogcompose.provider.ProviderConfig
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes

// ── Teaching State ────────────────────────────────────────────────────────────

/** Difficulty adapts based on student performance. */
enum class Difficulty { Beginner, Intermediate, Advanced }

@Serializable
data class TeachingState(
    val studentName: String = "",
    val age: Int = 0,
    val currentSubject: String = "math",
    val difficulty: Difficulty = Difficulty.Beginner,
    val conceptsCovered: List<String> = emptyList(),
    val correctAnswers: Int = 0,
    val totalQuestions: Int = 0,
    val sessionCount: Int = 0,
    val lastTopicPhoto: String? = null,
    val encouragement: String = "",
)

// ── Teaching Tools (shared across platforms) ───────────────────────────────────

class RecordConceptTool(
    override val stateStore: KoogStateStore<TeachingState>
) : StatefulTool<TeachingState>() {
    override val name = "RecordConcept"
    override val description = "Record a concept the student has mastered"
    override val permissionLevel = PermissionLevel.SAFE

    override suspend fun executeInternal(args: JsonObject): ToolResult {
        val concept = args["concept"]?.jsonPrimitive?.contentOrNull ?: "unknown"
        stateStore.update {
            it.copy(
                conceptsCovered = it.conceptsCovered + concept,
                encouragement = when (it.difficulty) {
                    Difficulty.Beginner -> "Amazing work! You're learning so fast! 🌟"
                    Difficulty.Intermediate -> "Excellent! You're really getting this! ⭐"
                    Difficulty.Advanced -> "Outstanding! You're mastering this! 🏆"
                }
            )
        }
        return ToolResult.Success("Recorded: $concept")
    }
}

class AdjustDifficultyTool(
    override val stateStore: KoogStateStore<TeachingState>
) : StatefulTool<TeachingState>() {
    override val name = "AdjustDifficulty"
    override val description = "Adjust teaching difficulty based on student performance"
    override val permissionLevel = PermissionLevel.SAFE

    override suspend fun executeInternal(args: JsonObject): ToolResult {
        val direction = args["direction"]?.jsonPrimitive?.contentOrNull
        val levels = Difficulty.entries
        val newDifficulty = when (direction) {
            "easier" -> levels.getOrNull(
                maxOf(0, stateStore.current.difficulty.ordinal - 1)
            ) ?: stateStore.current.difficulty
            "harder" -> levels.getOrNull(
                minOf(levels.size - 1, stateStore.current.difficulty.ordinal + 1)
            ) ?: stateStore.current.difficulty
            else -> stateStore.current.difficulty
        }
        stateStore.update { it.copy(difficulty = newDifficulty) }
        return ToolResult.Success("Difficulty set to $newDifficulty")
    }
}

class TrackProgressTool(
    override val stateStore: KoogStateStore<TeachingState>
) : StatefulTool<TeachingState>() {
    override val name = "TrackProgress"
    override val description = "Track whether the student answered correctly or needs help"
    override val permissionLevel = PermissionLevel.SAFE

    override suspend fun executeInternal(args: JsonObject): ToolResult {
        val correct = args["correct"]?.jsonPrimitive?.contentOrNull?.toBoolean() ?: false
        stateStore.update {
            it.copy(
                correctAnswers = it.correctAnswers + if (correct) 1 else 0,
                totalQuestions = it.totalQuestions + 1
            )
        }
        return ToolResult.Success(if (correct) "Correct! 🎉" else "Let's try again! 💪")
    }
}

// ── Agent Definition (shared) ──────────────────────────────────────────────────

/**
 * Builds the multi-phase home-tutor agent shared by every platform.
 *
 * [extraTools] lets platform targets plug in platform-specific capabilities
 * (e.g. Android's [SaveTopicPhotoTool]) into the "teach" phase without
 * duplicating the whole phase graph.
 */
fun buildTeachingContext(
    stateStore: KoogStateStore<TeachingState>,
    extraTools: List<StatefulTool<TeachingState>> = emptyList(),
    providerConfig: ProviderConfig = ProviderConfig.Ollama(model = "llama3.2"),
): KoogDefinition<TeachingState> {
    val recordConcept = RecordConceptTool(stateStore)
    val adjustDifficulty = AdjustDifficultyTool(stateStore)
    val trackProgress = TrackProgressTool(stateStore)

    return koogCompose<TeachingState> {
        provider {
            use(providerConfig)
        }

        initialState(stateStore, TeachingState.serializer())

        // Child-safe content filtering
        config {
            guardrails {
                rateLimit("TrackProgress", max = 30, per = 1.minutes)
            }
            stuckDetection {
                threshold = 4
                fallbackMessage = "Let's try a different approach! Sometimes taking a break helps."
            }
        }

        phases {
            // Phase 1: Greet the student and learn about them
            phase("greet", initial = true) {
                instructions {
                    val state = stateStore.current
                    """
                    You are a warm, patient, encouraging home tutor for children.
                    The student's name is ${if (state.studentName.isNotBlank()) state.studentName else "unknown"}.
                    ${if (state.age > 0) "They are ${state.age} years old." else ""}

                    Greet them enthusiastically. Learn their name and age if you don't know them.
                    Ask what subject they want to work on today (math, reading, science).
                    Keep your language simple and encouraging. Use emojis! 🌟
                    When you know their name and subject, use [RecordConcept] to note it.
                    Then transition to the assess phase.
                    """.trimIndent()
                }
                tool(recordConcept)
                onCondition("you know the student's name and subject", "assess")
            }

            // Phase 2: Assess current understanding
            phase("assess") {
                instructions {
                    """
                    Assess the student's current level in ${stateStore.current.currentSubject}.
                    Ask a simple question appropriate for their level:
                    - Beginner: very basic concepts (counting, simple addition)
                    - Intermediate: grade-level problems
                    - Advanced: challenge problems

                    Use [TrackProgress] to record if they got it right.
                    Use [AdjustDifficulty] to adapt based on their performance.
                    After 2-3 questions, move to the teach phase.
                    """.trimIndent()
                }
                tool(trackProgress)
                tool(adjustDifficulty)
                onCondition("the student has answered 2-3 questions", "teach")
            }

            // Phase 3: Teach new concepts
            phase("teach") {
                instructions {
                    """
                    Teach the student new concepts in ${stateStore.current.currentSubject}.
                    Explain step by step. Never just give answers — teach the method.
                    Use examples they can relate to (food, animals, games, friends).

                    If they show you a photo of their homework, analyze it carefully.
                    Use [RecordConcept] when they master a concept.

                    Check understanding with a practice question before moving on.
                    """.trimIndent()
                }
                tool(recordConcept)
                extraTools.forEach { tool(it) }
                onCondition("the student understands the concept", "practice")
            }

            // Phase 4: Practice with guided exercises
            phase("practice") {
                instructions {
                    """
                    Give the student practice problems at their level:
                    ${when (stateStore.current.difficulty) {
                        Difficulty.Beginner -> "Very simple problems. Lots of encouragement!"
                        Difficulty.Intermediate -> "Grade-appropriate problems. Gentle correction when wrong."
                        Difficulty.Advanced -> "Challenge problems. Push them to think deeply."
                    }}

                    Use [TrackProgress] for each question.
                    If they get 3+ correct in a row, use [AdjustDifficulty] to make it harder.
                    If they struggle, use [AdjustDifficulty] to make it easier and re-explain.
                    When they've done 5+ problems, move to review.
                    """.trimIndent()
                }
                tool(trackProgress)
                tool(adjustDifficulty)
                onCondition("the student has done at least 5 problems", "review")
            }

            // Phase 5: Review what they learned
            phase("review") {
                instructions {
                    val state = stateStore.current
                    val concepts = state.conceptsCovered.takeLast(5).joinToString(", ")
                    val accuracy = if (state.totalQuestions > 0) {
                        "${(state.correctAnswers * 100) / state.totalQuestions}%"
                    } else "N/A"
                    """
                    Review what the student learned today.
                    Concepts covered: $concepts
                    Accuracy: $accuracy

                    Summarize their progress. Celebrate what they did well! 🎉
                    If they struggled with something, note it gently and suggest practice.
                    Ask if they want to do more or wrap up for today.
                    """.trimIndent()
                }
                onCondition("the student wants to do more", "teach")
                onCondition("the student is done for today", "wrapup")
            }

            // Phase 6: Wrap up and encourage
            phase("wrapup") {
                instructions {
                    val state = stateStore.current
                    """
                    End the session on a positive note.
                    Remind ${state.studentName} what they accomplished today!
                    Tell them what to practice before next time.
                    Say goodbye warmly. They should feel proud! 🌟
                    """.trimIndent()
                }
            }
        }
    }
}

/**
 * Simple, in-memory entry point that works on every koog-compose target
 * (Android, iOS, desktop) with no platform-specific tools or persistence.
 *
 * This is the recommended starting point for trying the home-tutor sample
 * on iOS, where camera capture and Room persistence aren't wired up.
 */
@Composable
fun SimpleHomeTeachingApp(
    modifier: Modifier = Modifier,
    providerConfig: ProviderConfig = ProviderConfig.Ollama(model = "llama3.2"),
) {
    val snackbarHostState = remember { SnackbarHostState() }

    val session = remember(providerConfig) {
        val stateStore = KoogStateStore(TeachingState())
        val context = buildTeachingContext(stateStore, providerConfig = providerConfig) as KoogComposeContext<TeachingState>
        PhaseSession(
            context = context,
            executor = context.createExecutor(),
            sessionId = "home_teaching_${Clock.System.now().toEpochMilliseconds()}",
        )
    }

    val chatState = rememberChatState(handle = session, context = session.context)
    val currentPhase by session.currentPhase.collectAsState(initial = "")
    val state by requireNotNull(session.appState).collectAsState()

    HomeTeachingScreen(
        chatState = chatState,
        state = state,
        currentPhase = currentPhase,
        onSend = { chatState.send() },
        snackbarHostState = snackbarHostState,
        modifier = modifier,
    )
}

// ── Shared UI ────────────────────────────────────────────────────────────────

@Composable
fun HomeTeachingScreen(
    chatState: ChatState,
    state: TeachingState,
    currentPhase: String,
    onSend: (String) -> Unit,
    snackbarHostState: SnackbarHostState,
    modifier: Modifier = Modifier,
    leadingInputActions: @Composable () -> Unit = {},
) {
    Scaffold(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding(),
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TeachingTopBar(state, currentPhase)
        },
        bottomBar = {
            ChatInputBar(
                chatState = chatState,
                placeholder = "Type a question, show me homework, or say 'help'...",
                leadingActions = leadingInputActions,
            )
        },
    ) { innerPadding ->
        ChatMessageList(
            chatState = chatState,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            showSystemMessages = false,
            showToolCallMessages = true,
        )
    }
}

@Composable
fun TeachingTopBar(
    state: TeachingState,
    currentPhase: String,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(8.dp),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            // Phase indicator
            Text(
                text = when (currentPhase) {
                    "greet" -> "👋 Getting to know you"
                    "assess" -> "📝 Checking your level"
                    "teach" -> "📚 Learning time"
                    "practice" -> "✏️ Practice time"
                    "review" -> "🌟 Review"
                    "wrapup" -> "🎉 Great session!"
                    else -> "📖 Home Tutor"
                },
                style = MaterialTheme.typography.titleMedium,
            )

            // Student info
            if (state.studentName.isNotBlank()) {
                Text(
                    text = "${state.studentName} • ${state.difficulty.name} • ${state.currentSubject}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // Progress bar
            if (state.totalQuestions > 0) {
                val accuracy = state.correctAnswers.toFloat() / state.totalQuestions.toFloat()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Default.Star, contentDescription = null, modifier = Modifier.padding(end = 4.dp))
                    LinearProgressIndicator(
                        progress = { accuracy },
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "${state.correctAnswers}/${state.totalQuestions}",
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(start = 4.dp),
                    )
                }
            }

            // Concepts learned
            if (state.conceptsCovered.isNotEmpty()) {
                Text(
                    text = "Learned: ${state.conceptsCovered.takeLast(3).joinToString(", ")}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
}
