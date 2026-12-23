package com.github.uncomplexco.sidekick.adapters.sqlite

import com.github.uncomplexco.sidekick.application.chat.BatchKey
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.ports.IncomingMessagesRepository
import com.github.uncomplexco.sidekick.ports.PendingIncomingMessage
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
    override suspend fun append(key: BatchKey, message: IncomingMessage): Long =
        withContext(Dispatchers.IO) {
            jdbc
                .sql(
                    """
                    INSERT INTO pending_incoming_messages (platform, batch_key, queued_at, message_json)
                    VALUES (?, ?, ?, ?)
                    RETURNING id
                    """
                        .trimIndent()
                )
                .params(
                    key.conversationId.platform.name,
                    key.storageKey(),
                    Instant.now().toString(),
                    Json.encodeToString(message),
                )
                .query(Long::class.javaObjectType)
                .single()
        }

    override suspend fun drain(keys: Set<BatchKey>): List<PendingIncomingMessage> {
        if (keys.isEmpty()) return emptyList()

        val storageKeys = keys.associateBy { it.conversationId.platform.name to it.storageKey() }
        val placeholders = storageKeys.keys.joinToString(", ") { "(?, ?)" }
        val parameters = storageKeys.keys.flatMap { (platform, key) -> listOf(platform, key) }
        return withContext(Dispatchers.IO) {
            transactions.execute {
                jdbc
                    .sql(
                        """
                        DELETE FROM pending_incoming_messages
                        WHERE (platform, batch_key) IN (VALUES $placeholders)
                        RETURNING id, platform, batch_key, message_json
                        """
                            .trimIndent()
                    )
                    .params(parameters)
                    .query { row, _ ->
                        PendingIncomingMessage(
                            row.getLong("id"),
                            storageKeys.getValue(
                                row.getString("platform") to row.getString("batch_key")
                            ),
                            Json.decodeFromString<IncomingMessage>(row.getString("message_json")),
                        )
                    }
                    .list()
                    .sortedBy { it.id }
            }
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
