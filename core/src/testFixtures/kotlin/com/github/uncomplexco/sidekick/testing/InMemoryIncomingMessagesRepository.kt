package com.github.uncomplexco.sidekick.testing

import com.github.uncomplexco.sidekick.application.chat.BatchKey
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.ports.IncomingMessagesRepository

class InMemoryIncomingMessagesRepository : IncomingMessagesRepository {
    private val pending = mutableMapOf<BatchKey, MutableList<IncomingMessage>>()

    override suspend fun append(key: BatchKey, message: IncomingMessage) {
        pending.getOrPut(key) { mutableListOf() }.add(message)
    }

    override suspend fun drain(key: BatchKey) = pending.remove(key).orEmpty()
}
