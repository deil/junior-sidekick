package com.github.uncomplexco.sidekick.ports

import java.time.Instant
import kotlinx.serialization.json.JsonElement

interface InboxRepository {
    /** Adds an item to an existing session. Throws if the session UID is unknown. */
    suspend fun enqueue(sessionUid: String, type: String, payload: JsonElement)

    /** Removes and returns the session's items in insertion order, atomically. */
    suspend fun drain(sessionUid: String): List<InboxItem>
}

data class InboxItem(
    val id: Long,
    val type: String,
    val queuedAt: Instant,
    val payload: JsonElement,
)
