package com.github.uncomplexco.sidekick.adapters.sqlite

import com.github.uncomplexco.sidekick.application.chat.BatchKey
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.ports.IncomingMessagesRepository
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.transaction.support.TransactionTemplate

@Repository
class SqliteIncomingMessagesRepository(
    private val jdbc: JdbcClient,
    private val transactions: TransactionTemplate,
) : IncomingMessagesRepository {
    override suspend fun append(key: BatchKey, message: IncomingMessage) {
        withContext(Dispatchers.IO) {
            jdbc
                .sql(
                    """
                    INSERT INTO pending_incoming_messages (platform, batch_key, queued_at, message_json)
                    VALUES (?, ?, ?, ?)
                    """
                        .trimIndent()
                )
                .params(
                    key.conversationId.platform.name,
                    key.storageKey(),
                    Instant.now().toString(),
                    Json.encodeToString(message),
                )
                .update()
        }
    }

    override suspend fun drain(key: BatchKey): List<IncomingMessage> =
        withContext(Dispatchers.IO) {
            transactions.execute {
                jdbc
                    .sql(
                        """
                        DELETE FROM pending_incoming_messages WHERE platform = ? AND batch_key = ?
                        RETURNING id, message_json
                        """
                            .trimIndent()
                    )
                    .params(key.conversationId.platform.name, key.storageKey())
                    .query { row, _ ->
                        row.getLong("id") to
                            Json.decodeFromString<IncomingMessage>(row.getString("message_json"))
                    }
                    .list()
                    .sortedBy { it.first }
                    .map { it.second }
            }
        }

    private fun BatchKey.storageKey(): String {
        val conversation = conversationId
        val parts =
            when (this) {
                is BatchKey.Thread ->
                    listOf(
                        "thread",
                        conversation.kind.name,
                        conversation.channelId,
                        conversation.threadId,
                    )
                is BatchKey.Single ->
                    listOf(
                        "single",
                        conversation.kind.name,
                        conversation.channelId,
                        conversation.threadId,
                        threadId,
                    )
            }
        return Json.encodeToString(parts)
    }
}
