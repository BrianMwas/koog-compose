package io.github.koogcompose.security

import io.github.koogcompose.observability.currentTimeMs
import io.github.koogcompose.tool.SecureTool
import io.github.koogcompose.tool.ToolResult
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration.Companion.milliseconds

/**
 * Holds the results of tools that have a [SecureTool.cacheTtl], by tool name and arguments.
 *
 * Every session has its own, so that nobody gets to see what a tool returned to someone else.
 */
internal class ToolResultCache(private val now: () -> Long = ::currentTimeMs) {

    private data class Key(val toolName: String, val args: JsonObject)
    private class Entry(val result: ToolResult, val storedAtMs: Long, val expiresAtMs: Long)

    class Hit(val result: ToolResult, val ageMs: Long)

    private val mutex = Mutex()
    private val entries = mutableMapOf<Key, Entry>()

    suspend fun find(tool: SecureTool, args: JsonObject): Hit? {
        if (tool.cacheTtl == null) return null
        return mutex.withLock {
            removeExpired()
            entries[Key(tool.name, args)]?.let { Hit(it.result, now() - it.storedAtMs) }
        }
    }

    /** Failures and denials are not stored: the next attempt may well succeed. */
    suspend fun store(tool: SecureTool, args: JsonObject, result: ToolResult) {
        val ttl = tool.cacheTtl ?: return
        if (ttl <= 0.milliseconds || (result !is ToolResult.Success && result !is ToolResult.Structured<*>)) return
        mutex.withLock {
            val storedAt = now()
            val expiresAt = (storedAt.milliseconds + ttl).inWholeMilliseconds
            entries[Key(tool.name, args)] = Entry(result, storedAt, expiresAt)
        }
    }

    suspend fun clear() = mutex.withLock { entries.clear() }

    private fun removeExpired() {
        val now = now()
        // The user can set the clock back, which would make an old result look fresh.
        entries.values.removeAll { now >= it.expiresAtMs || now < it.storedAtMs }
    }
}
