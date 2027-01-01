package io.github.koogcompose.session

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

/** Converts app state to and from the JSON that a [SessionStore] keeps in [AgentSession.serializedState]. */
internal class StateCodec<S>(
    private val serializer: KSerializer<S>,
    private val migration: StateMigration<S>?,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        // Without this, a value that equals its default isn't stored, and would change with the default.
        encodeDefaults = true
    }

    val version: Int = migration?.schemaVersion ?: 1

    fun encode(state: S): String = json.encodeToString(serializer, state)

    suspend fun decode(stored: String, storedVersion: Int): S {
        if (migration == null) return json.decodeFromString(serializer, stored)
        val state = json.parseToJsonElement(stored).jsonObject
        return migration.decodeMigrated(
            if (storedVersion < version) migration.migrate(state, storedVersion) else state
        )
    }
}
