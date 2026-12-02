package com.github.uncomplexco.sidekick.adapters.sqlite

import com.github.uncomplexco.sidekick.application.core.Task
import com.github.uncomplexco.sidekick.ports.TasksRepository
import java.time.Instant
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository

@Repository
class SqliteTasksRepository(private val sidekickJdbcClient: JdbcClient) : TasksRepository {
    override fun insert(
        uid: String,
        sessionId: Long,
        parentSessionId: Long?,
        description: String,
        subagentType: String,
        prompt: String,
        startedAt: Instant,
    ): Task {
        val id =
            sidekickJdbcClient
                .sql(
                    """
                    INSERT INTO tasks (uid, session_id, parent_session_id, description,
                        subagent_type, prompt, started_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    RETURNING id
                    """
                        .trimIndent()
                )
                .param(uid)
                .param(sessionId)
                .param(parentSessionId)
                .param(description)
                .param(subagentType)
                .param(prompt)
                .param(startedAt.toString())
                .query(Long::class.java)
                .single()

        return Task(
            id,
            uid,
            sessionId,
            parentSessionId,
            description,
            subagentType,
            prompt,
            startedAt,
        )
    }
}
