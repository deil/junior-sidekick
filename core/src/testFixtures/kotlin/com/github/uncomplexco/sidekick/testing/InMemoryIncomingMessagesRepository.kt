package com.github.uncomplexco.sidekick.testing

import com.github.uncomplexco.sidekick.application.chat.BatchKey
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.ports.IncomingMessagesRepository
import com.github.uncomplexco.sidekick.ports.PendingIncomingMessage

class InMemoryIncomingMessagesRepository : IncomingMessagesRepository {
    private val pending = mutableListOf<PendingIncomingMessage>()
    private var nextId = 1L

    override suspend fun append(key: BatchKey, message: IncomingMessage): Long {
        val id = nextId++
        pending += PendingIncomingMessage(id, key, message)
        return id
    }

    override suspend fun drain(keys: Set<BatchKey>): List<PendingIncomingMessage> {
        val selected = pending.filter { it.key in keys }
        pending.removeAll { it.key in keys }
        return selected
    }
}
