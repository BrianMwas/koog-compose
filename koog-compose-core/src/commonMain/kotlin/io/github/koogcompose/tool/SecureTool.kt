package io.github.koogcompose.tool

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration

/**
 * Describes a single parameter of a [SecureTool] for inline schema rendering and bridge conversion.
 */
public data class ParameterDescriptor(
    val name: String,
    val type: String,
    val required: Boolean = true,
    val description: String = "",
    val default: String? = null
)

/**
 * Permission levels for AI tools within the koog-compose framework.
 */
public enum class PermissionLevel {
    /** Tools that are safe to execute without user intervention. */
    SAFE,
    /** Tools that require explicit user confirmation before execution. */
    SENSITIVE,
    /** Tools that require high-friction confirmation. */
    CRITICAL;
}

/**
 * Hints for error recovery that guide the agent's next action.
 * Carries metadata about transient vs. permanent failures and user actions needed.
 */
public sealed class RecoveryHint {
    /** No special recovery needed — treat as a permanent failure. */
    public object None : RecoveryHint()

    /** Transient failure — safe to retry after a delay (backoff strategy applied). */
    public object RetryAfterDelay : RecoveryHint()

    /** User action required before retry — ask the user for confirmation or input. */
    public data class RequiresUserAction(val prompt: String) : RecoveryHint()

    /** Fall back to a degraded mode or default value instead of failing. */
    public data class DegradedFallback(val fallbackValue: String) : RecoveryHint()
}

/**
 * The result of a tool execution.
 * Extended with recovery hints to enable sophisticated error handling and agent recovery.
 */
public sealed class ToolResult {
    public data class Success(val output: String) : ToolResult()

    public data class Denied(
        val reason: String = "User denied permission",
        val recoveryHint: RecoveryHint = RecoveryHint.None,
    ) : ToolResult()

    public data class Failure(
        val message: String,
        val retryable: Boolean = false,
        val recoveryHint: RecoveryHint = RecoveryHint.None,
    ) : ToolResult()

    /** NEW — typed structured result. */
    public data class Structured<T>(
        val data: T,
        val serializer: KSerializer<T>,
    ) : ToolResult() {
        /** Renders [data] as a JSON string for the LLM. */
        public fun toJson(): String =
            Json.encodeToString(serializer, data)
    }
}

/**
 * Represents a tool that can be executed by the AI agent with security constraints.
 */
public interface SecureTool {
    /** The unique name of the tool, used by the LLM to identify it. */
    public val name: String
    /** A description of what the tool does, used by the LLM for discovery. */
    public val description: String
    /** The framework-level [PermissionLevel] required for this tool. */
    public val permissionLevel: PermissionLevel
    /** Optional JSON schema for the tool's parameters. */
    public val parametersSchema: JsonObject? get() = null

    /**
     * Reference marker for use in phase instruction strings.
     *
     * Instead of hard-coding `"[ToolName]"` in your instructions, use
     * this property so the reference stays in sync with the tool's name:
     *
     * ```kotlin
     * val checkBalance = CheckBalanceTool(stateStore)
     * phase("payment") {
     *     instructions { "Use ${checkBalance.ref} to check funds." }
     *     tool(checkBalance)
     * }
     * ```
     *
     * Resolved at build time by [ToolRefResolver]. Throws
     * [UnresolvedToolRefException] if the tool isn't registered.
     */
    public val ref: String
        get() = "[$name]"

    /**
     * Describes the parameters this tool accepts.
     */
    public fun describeParameters(): List<ParameterDescriptor> = emptyList()
    
    /** 
     * Optional list of platform-specific system permissions required by this tool.
     */
    public val requiredSystemPermissions: List<String> get() = emptyList()

    /**
     * How long a successful result may be reused when the agent calls this tool again with the same
     * arguments. Null, the default, runs the tool every time.
     *
     * Only for tools that look something up. While a result is reused, the tool doesn't run, doesn't
     * count towards rate limits, and the user isn't asked again. Each session keeps its own results,
     * until it is reset.
     */
    public val cacheTtl: Duration? get() = null

    /** Executes the tool with the provided [args]. */
    public suspend fun execute(args: JsonObject): ToolResult

    /**
     * Validates the args delivered by the LLM before execution.
     *
     * Override to enforce required fields, types, or value ranges.
     * Returning [ValidationResult.Invalid] blocks execution and surfaces
     * the reason as a [ToolResult.Failure] — the LLM sees it and can retry.
     *
     * Default implementation accepts all args.
     */
    public fun validateArgs(args: JsonObject): ValidationResult = ValidationResult.Valid

    /** Returns a human-readable message to show the user when requesting confirmation. */
    public fun confirmationMessage(args: JsonObject): String = description
}

/**
 * A simple tool that does nothing, useful for testing or placeholders.
 */
public class NoOpTool(
    override val name: String,
    override val description: String,
    override val permissionLevel: PermissionLevel
) : SecureTool {
    override suspend fun execute(args: JsonObject): ToolResult {
        return ToolResult.Success("No-op tool executed")
    }
}
