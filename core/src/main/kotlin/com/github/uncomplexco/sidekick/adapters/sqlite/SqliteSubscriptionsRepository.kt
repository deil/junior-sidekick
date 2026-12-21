package com.github.uncomplexco.sidekick.adapters.sqlite

import com.github.uncomplexco.sidekick.application.core.SubscriptionSource
import com.github.uncomplexco.sidekick.ports.SubscriptionsRepository
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

@Repository
class SqliteSubscriptionsRepository(private val sidekickJdbcClient: JdbcClient) :
    SubscriptionsRepository {
    override fun subscribe(sessionUid: String, source: SubscriptionSource): Boolean =
        sidekickJdbcClient
            .sql(
                """
                INSERT INTO subscriptions (session_id, source_type, source_key)
                VALUES ((SELECT id FROM sessions WHERE uid = ?), ?, ?)
                ON CONFLICT (source_type, source_key, session_id) DO NOTHING
                """
                    .trimIndent()
            )
            .param(sessionUid)
            .param(source.type)
            .param(source.key)
            .update() == 1

    override fun unsubscribe(sessionUid: String, source: SubscriptionSource): Boolean =
        sidekickJdbcClient
            .sql(
                """
                DELETE FROM subscriptions
                WHERE session_id = (SELECT id FROM sessions WHERE uid = ?)
                    AND source_type = ? AND source_key = ?
                """
                    .trimIndent()
            )
            .param(sessionUid)
            .param(source.type)
            .param(source.key)
            .update() == 1

    override fun findSessionUids(source: SubscriptionSource): Set<String> =
        sidekickJdbcClient
            .sql(
                """
                SELECT sessions.uid
                FROM subscriptions JOIN sessions ON sessions.id = subscriptions.session_id
                WHERE subscriptions.source_type = ? AND subscriptions.source_key = ?
                """
                    .trimIndent()
            )
            .param(source.type)
            .param(source.key)
            .query { row, _ -> row.getString("uid") }
            .set()
}
