package com.github.uncomplexco.sidekick.adapters.sqlite

import com.github.uncomplexco.sidekick.application.core.Session
import com.github.uncomplexco.sidekick.ports.SessionsRepository
import java.time.Instant
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

@Repository
class SqliteSessionsRepository(private val sidekickJdbcClient: JdbcClient) : SessionsRepository {
    override fun findByUid(uid: String): Session? =
        sidekickJdbcClient
            .sql("SELECT id, uid, project_id, started_at FROM sessions WHERE uid = ?")
            .param(uid)
            .query { row, _ ->
                Session(
                    id = row.getLong("id"),
                    uid = row.getString("uid"),
                    projectId = row.getLong("project_id").takeUnless { row.wasNull() },
                    startedAt = Instant.parse(row.getString("started_at")),
                )
            }
            .optional()
            .orElse(null)

    override fun insert(uid: String, projectId: Long?, startedAt: Instant): Session {
        val id =
            sidekickJdbcClient
                .sql(
                    "INSERT INTO sessions (uid, project_id, started_at) VALUES (?, ?, ?) RETURNING id"
                )
                .param(uid)
                .param(projectId)
                .param(startedAt.toString())
                .query(Long::class.java)
                .single()

        return Session(id, uid, projectId, startedAt)
    }

    override fun insertIfAbsent(uid: String, projectId: Long?, startedAt: Instant): Boolean =
        sidekickJdbcClient
            .sql(
                """
                INSERT INTO sessions (uid, project_id, started_at) VALUES (?, ?, ?)
                ON CONFLICT (uid) DO NOTHING
                """
                    .trimIndent()
            )
            .param(uid)
            .param(projectId)
            .param(startedAt.toString())
            .update() == 1
}
