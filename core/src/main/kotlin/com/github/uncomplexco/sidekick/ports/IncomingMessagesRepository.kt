package com.github.uncomplexco.sidekick.ports

import com.github.uncomplexco.sidekick.application.chat.BatchKey
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage

interface IncomingMessagesRepository {
    suspend fun append(key: BatchKey, message: IncomingMessage): Long

    suspend fun drain(keys: Set<BatchKey>): List<PendingIncomingMessage>
}

data class PendingIncomingMessage(val id: Long, val key: BatchKey, val message: IncomingMessage)
