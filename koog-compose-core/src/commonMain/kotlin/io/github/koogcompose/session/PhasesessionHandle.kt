package io.github.koogcompose.session

import ai.koog.prompt.executor.model.PromptExecutor
import io.github.koogcompose.layout.DefaultLayoutDirectiveProcessor
import io.github.koogcompose.security.PermissionManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow

/** Gives the UI layer a [PhaseSession] as a [KoogSessionHandle]. */
public class PhaseSessionHandle<S>(
    private val delegate: PhaseSession<S>,
) : KoogSessionHandle by delegate {

    public val context: KoogComposeContext<S>
        get() = delegate.context

    override val permissionManager: PermissionManager
        get() = delegate.permissionManager

    public val appState: StateFlow<S>?
        get() = delegate.appState

    public val currentPhase: StateFlow<String>
        get() = delegate.currentPhase

    public val lastResponse: StateFlow<String?>
        get() = delegate.lastResponse

    public val turnId: StateFlow<Int>
        get() = delegate.turnId

    /** Non-null when the session was built with a `layout { }` block. */
    public val layoutProcessor: DefaultLayoutDirectiveProcessor?
        get() = delegate.layoutProcessor
}

/**
 * Creates a [PhaseSessionHandle] for a single-agent context.
 *
 * [executor] is passed explicitly — [PhaseSession] is wired directly to
 * Koog's AIAgent pipeline and requires a real [PromptExecutor]. The caller
 * (ViewModel) owns the executor lifetime.
 */
public fun <S> singleAgentHandle(
    context: KoogComposeContext<S>,
    executor: PromptExecutor,
    sessionId: String,
    store: SessionStore = InMemorySessionStore(),
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
): PhaseSessionHandle<S> = PhaseSessionHandle(
    PhaseSession(
        context   = context,
        executor  = executor,
        sessionId = sessionId,
        store     = store,
        scope     = scope,
    )
)

// ── Multi-agent handle ────────────────────────────────────────────────────────

/** Gives the UI layer a [SessionRunner] as a [KoogSessionHandle]. */
public class SessionRunnerHandle<S>(
    private val delegate: SessionRunner<S>,
) : KoogSessionHandle by delegate {

    public val context: KoogComposeContext<S>
        get() = delegate.session.contextFor(delegate.session.mainAgent)

    override val permissionManager: PermissionManager
        get() = delegate.permissionManager

    public val activeAgentName: StateFlow<String>
        get() = delegate.activeAgentName

    public val currentPhase: StateFlow<String>
        get() = delegate.currentPhase

    public val lastResponse: StateFlow<String?>
        get() = delegate.lastResponse

    public val turnId: StateFlow<Int>
        get() = delegate.turnId

    public val appState: StateFlow<S>?
        get() = delegate.appState
}

/**
 * Creates a [SessionRunnerHandle] for a multi-agent [KoogSession].
 *
 * The executor is built inside [SessionRunner] from the session's provider
 * config — call sites never need to import [PromptExecutor] directly.
 *
 * @param testExecutor Optional executor for testing. When null, built from
 *   the session's provider config.
 */
public fun <S> multiAgentHandle(
    session: KoogSession<S>,
    sessionId: String,
    scope: CoroutineScope = CoroutineScope(Dispatchers.Default),
    testExecutor: PromptExecutor? = null,
): SessionRunnerHandle<S> = SessionRunnerHandle(
    SessionRunner(
        session      = session,
        sessionId    = sessionId,
        scope        = scope,
        testExecutor = testExecutor,
    )
)
