package io.github.koogcompose.event

import ai.koog.agents.features.eventHandler.feature.EventHandlerConfig
import ai.koog.serialization.JSONPrimitive
import io.github.koogcompose.tool.SecureTool
import io.github.koogcompose.tool.ToolResult
import io.github.koogcompose.tool.toolResultOf
import kotlinx.serialization.json.JsonObject
import kotlin.time.Clock

internal fun confirmationRequested(
    tool: SecureTool,
    args: JsonObject,
    turnId: String,
    phaseName: String?,
): KoogEvent = KoogEvent.ToolConfirmationRequested(
    timestampMs = Clock.System.now().toEpochMilliseconds(),
    turnId = turnId,
    phaseName = phaseName,
    toolCallId = null,
    toolName = tool.name,
    permissionLevel = tool.permissionLevel,
    confirmationMessage = tool.confirmationMessage(args),
)

/**
 * Installs the Koog [EventHandler] feature into a FeatureContext block and maps
 * its callbacks to [EventHandlers.dispatch] calls.
 *
 * Call this directly inside the `installFeatures { }` block of an AIAgent.
 *
 * @param eventHandlers   The koog-compose event handler registry.
 * @param phaseName       Lambda returning the active phase name.
 * @param turnIdProvider  Lambda returning the current turn ID.
 */
internal fun EventHandlerConfig.installKoogEventHandlers(
    eventHandlers: EventHandlers,
    phaseName: () -> String?,
    turnIdProvider: () -> String,
) {
    suspend fun dispatchToolFailure(toolName: String, toolCallId: String?, message: String) {
        eventHandlers.dispatch(
            KoogEvent.ToolExecutionCompleted(
                timestampMs = Clock.System.now().toEpochMilliseconds(),
                turnId = turnIdProvider(),
                phaseName = phaseName(),
                toolCallId = toolCallId,
                toolName = toolName,
                result = ToolResult.Failure(message),
            )
        )
    }

    onToolCallStarting { eventContext ->
        runCatching {
            eventHandlers.dispatch(
                KoogEvent.ToolCallRequested(
                    timestampMs = Clock.System.now().toEpochMilliseconds(),
                    turnId = turnIdProvider(),
                    phaseName = phaseName(),
                    toolCallId = eventContext.toolCallId,
                    toolName = eventContext.toolName,
                    args = eventContext.toolArgs
                        .let { kotlinx.serialization.json.Json.parseToJsonElement(it.toString()) }
                        .let { it as? kotlinx.serialization.json.JsonObject }
                        ?: kotlinx.serialization.json.buildJsonObject { }
                )
            )
        }
    }

    onToolCallCompleted { eventContext ->
        runCatching {
            eventHandlers.dispatch(
                KoogEvent.ToolExecutionCompleted(
                    timestampMs = Clock.System.now().toEpochMilliseconds(),
                    turnId = turnIdProvider(),
                    phaseName = phaseName(),
                    toolCallId = eventContext.toolCallId,
                    toolName = eventContext.toolName,
                    result = toolResultOf((eventContext.toolResult as? JSONPrimitive)?.content.orEmpty()),
                )
            )
        }
    }

    onToolValidationFailed { eventContext ->
        dispatchToolFailure(eventContext.toolName, eventContext.toolCallId, eventContext.message)
    }

    onToolCallFailed { eventContext ->
        dispatchToolFailure(eventContext.toolName, eventContext.toolCallId, eventContext.message)
    }

    onAgentCompleted { eventContext ->
        runCatching {
            eventHandlers.dispatch(
                KoogEvent.TurnCompleted(
                    timestampMs = Clock.System.now().toEpochMilliseconds(),
                    turnId = turnIdProvider(),
                    phaseName = phaseName(),
                    assistantMessageId = eventContext.result?.toString() ?: "",
                    toolNames = emptyList()
                )
            )
        }
    }

    onAgentExecutionFailed { eventContext ->
        runCatching {
            eventHandlers.dispatch(
                KoogEvent.TurnFailed(
                    timestampMs = Clock.System.now().toEpochMilliseconds(),
                    turnId = turnIdProvider(),
                    phaseName = phaseName(),
                    message = eventContext.error.message ?: "Unknown error"
                )
            )
        }
    }
}
