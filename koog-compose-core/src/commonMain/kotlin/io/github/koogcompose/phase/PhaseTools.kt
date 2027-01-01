package io.github.koogcompose.phase

import ai.koog.agents.core.tools.Tool
import io.github.koogcompose.tool.SecureTool
import io.github.koogcompose.tool.ToolResult
import io.github.koogcompose.tool.toKoogTool
import kotlinx.serialization.json.JsonObject
import ai.koog.agents.core.tools.ToolRegistry as KoogToolRegistry

/**
 * What the model gets to see while a phase, or one step of it, is active.
 *
 * @param name The phase name, or the qualified step name for a subphase.
 * @param phaseName The top-level phase this belongs to.
 * @param instructions Read on entry, because they can depend on app state.
 * @param tools The tools the model is offered, including the ones that trigger [transitions].
 */
internal class PhaseScope(
    val name: String,
    val phaseName: String,
    val instructions: () -> List<String>,
    val tools: List<SecureTool>,
    val transitions: List<PhaseTransition>,
    val runsToolsInParallel: Boolean = false,
)

/**
 * Splits this phase into the scopes a turn goes through, in order. Only a phase with subphases has
 * more than one, and only its last step can leave the phase.
 *
 * @param globalTools Offered in every phase.
 */
internal fun Phase.toScopes(globalTools: List<SecureTool>): List<PhaseScope> {
    val ownTools = globalTools + toolRegistry.all

    fun scope(
        name: String = this.name,
        parts: List<Phase> = emptyList(),
        transitions: List<PhaseTransition> = this.transitions,
    ) = PhaseScope(
        name = name,
        phaseName = this.name,
        instructions = { (listOf(this) + parts).map { it.currentInstructions().trim() } },
        tools = (ownTools + parts.flatMap { it.toolRegistry.all } + transitions.map { it.toTool() })
            .distinctBy { it.name },
        transitions = transitions,
        runsToolsInParallel = hasParallel,
    )

    return when {
        hasParallel -> listOf(scope(parts = parallelGroups.flatten()))
        hasSubphases -> subphases.mapIndexed { index, step ->
            scope(
                name = step.name,
                parts = listOf(step),
                transitions = if (index == subphases.lastIndex) transitions else emptyList(),
            )
        }
        else -> listOf(scope())
    }
}

/** Every tool declared in this phase, including its subphases and parallel branches. */
internal fun Phase.allTools(): List<SecureTool> =
    toolRegistry.all + (subphases + parallelGroups.flatten()).flatMap { it.allTools() }

/**
 * Runs the tool that the active phase has under a given name.
 *
 * koog looks up tool calls in one registry for the whole agent, not in the phase that offered them,
 * so [registry] has to hold every tool. To still keep each tool inside its phase, the registered
 * ones only forward: a call fails if the active phase has no such tool, and two phases can use the
 * same name for different tools.
 */
internal class PhaseTools(scopes: List<PhaseScope>, private val guard: (SecureTool) -> SecureTool) {

    private val guarded: Map<PhaseScope, Map<String, SecureTool>> =
        scopes.associateWith { scope -> scope.tools.associate { it.name to guard(it) } }

    private var active: Map<String, SecureTool> = emptyMap()

    val registry: KoogToolRegistry = KoogToolRegistry {
        scopes.flatMap { it.tools }
            .distinctBy { it.name }
            .forEach { tool(ForwardingTool(it).toKoogTool()) }
    }

    /** The tools to offer the model in [scope]. */
    fun offeredIn(scope: PhaseScope): List<Tool<*, *>> = guarded.getValue(scope).values.map { it.toKoogTool() }

    fun activate(scope: PhaseScope) {
        active = guarded.getValue(scope)
    }

    private inner class ForwardingTool(declaration: SecureTool) : SecureTool by declaration {
        override suspend fun execute(args: JsonObject): ToolResult =
            active[name]?.execute(args)
                ?: ToolResult.Failure("$name is not available in the current phase.")
    }
}
