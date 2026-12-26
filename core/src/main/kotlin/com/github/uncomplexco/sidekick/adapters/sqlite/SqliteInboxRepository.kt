package com.github.uncomplexco.sidekick.adapters.sqlite

import com.github.uncomplexco.sidekick.ports.InboxItem
import com.github.uncomplexco.sidekick.ports.InboxRepository
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.transaction.support.TransactionTemplate

@Repository
class SqliteInboxRepository(
    private val sidekickJdbcClient: JdbcClient,
    private val sidekickTransactions: TransactionTemplate,
) : InboxRepository {
    override suspend fun enqueue(sessionUid: String, type: String, payload: JsonElement) {
        withContext(Dispatchers.IO) {
            val inserted =
                sidekickJdbcClient
                    .sql(
                        """
                        INSERT INTO inbox_items (session_id, type, queued_at, payload_json)
                        SELECT id, ?, ?, ? FROM sessions WHERE uid = ?
                        """
                            .trimIndent()
                    )
                    .params(type, Instant.now().toString(), payload.toString(), sessionUid)
                    .update()

            check(inserted == 1) { "Unknown session UID: $sessionUid" }
        }
    }

    override suspend fun drain(sessionUid: String): List<InboxItem> =
        withContext(Dispatchers.IO) {
            sidekickTransactions.execute {
                sidekickJdbcClient
                    .sql(
                        """
                        DELETE FROM inbox_items
                        WHERE session_id = (SELECT id FROM sessions WHERE uid = ?)
                        RETURNING id, type, queued_at, payload_json
                        """
                            .trimIndent()
                    )
                    .param(sessionUid)
                    .query { row, _ ->
                        InboxItem(
                            id = row.getLong("id"),
                            type = row.getString("type"),
                            queuedAt = Instant.parse(row.getString("queued_at")),
                            payload = Json.parseToJsonElement(row.getString("payload_json")),
                        )
                    }
                    .list()
                    .sortedBy { it.id }
            }
        }
}
