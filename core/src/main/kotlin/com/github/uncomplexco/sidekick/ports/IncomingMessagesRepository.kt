package com.github.uncomplexco.sidekick.ports

import com.github.uncomplexco.sidekick.application.chat.BatchKey
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage

interface IncomingMessagesRepository {
    suspend fun append(key: BatchKey, message: IncomingMessage)

    suspend fun drain(key: BatchKey): List<IncomingMessage>
}
