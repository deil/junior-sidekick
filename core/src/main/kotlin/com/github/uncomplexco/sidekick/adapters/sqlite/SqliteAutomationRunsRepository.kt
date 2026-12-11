package com.github.uncomplexco.sidekick.adapters.sqlite

import com.github.uncomplexco.sidekick.ports.AutomationRunsRepository
import java.time.Instant
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

@Repository
class SqliteAutomationRunsRepository(private val sidekickJdbcClient: JdbcClient) :
    AutomationRunsRepository {
    override fun insert(automationId: Long, sessionId: Long, startedAt: Instant): Long =
        sidekickJdbcClient
            .sql(
                """
                INSERT INTO automation_runs (automation_id, session_id, started_at)
                VALUES (?, ?, ?)
                RETURNING id
                """
                    .trimIndent()
            )
            .param(automationId)
            .param(sessionId)
            .param(startedAt.toString())
            .query(Long::class.java)
            .single()

    override fun finish(id: Long, finishedAt: Instant) {
        val updated =
            sidekickJdbcClient
                .sql("UPDATE automation_runs SET finished_at = ? WHERE id = ?")
                .param(finishedAt.toString())
                .param(id)
                .update()
        check(updated == 1) { "Automation run not found: $id" }
    }
}
