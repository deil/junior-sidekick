package com.github.uncomplexco.sidekick.testing

import com.github.uncomplexco.sidekick.ports.InboxItem
import com.github.uncomplexco.sidekick.ports.InboxRepository
import com.github.uncomplexco.sidekick.ports.SessionsRepository
import java.time.Instant
import kotlinx.serialization.json.JsonElement

class InMemoryInboxRepository(
    private val sessions: SessionsRepository,
    private val afterDrain: suspend (List<InboxItem>) -> Unit = {},
) : InboxRepository {
    private val items = mutableMapOf<String, MutableList<InboxItem>>()
    private var nextId = 1L

    override suspend fun enqueue(sessionUid: String, type: String, payload: JsonElement) {
        checkNotNull(sessions.findByUid(sessionUid)) { "Unknown session UID: $sessionUid" }
        synchronized(this) {
            items
                .getOrPut(sessionUid) { mutableListOf() }
                .add(InboxItem(nextId++, type, Instant.EPOCH, payload))
        }
    }

    override suspend fun drain(sessionUid: String): List<InboxItem> =
        synchronized(this) { items.remove(sessionUid).orEmpty() }.also { afterDrain(it) }

    @Synchronized
    fun pending(sessionUid: String): List<InboxItem> = items[sessionUid].orEmpty().toList()
}
