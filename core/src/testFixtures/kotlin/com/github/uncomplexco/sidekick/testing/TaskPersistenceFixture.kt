package com.github.uncomplexco.sidekick.testing

import com.github.uncomplexco.sidekick.adapters.sqlite.SqliteConfiguration
import com.github.uncomplexco.sidekick.adapters.sqlite.SqliteInboxRepository
import com.github.uncomplexco.sidekick.adapters.sqlite.SqliteProjectsRepository
import com.github.uncomplexco.sidekick.adapters.sqlite.SqliteSessionsRepository
import com.github.uncomplexco.sidekick.adapters.sqlite.SqliteSubscriptionsRepository
import com.github.uncomplexco.sidekick.adapters.sqlite.SqliteTasksRepository
import com.github.uncomplexco.sidekick.adapters.sqlite.SqliteTransactionRunner
import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.core.Session
import com.github.uncomplexco.sidekick.application.core.Task
import com.github.uncomplexco.sidekick.application.core.TaskRecorder
import java.nio.file.Path
import java.time.Instant

class TaskPersistenceFixture(config: AgentConfig) {
    constructor(
        root: Path
    ) : this(AgentConfig("Test", root.resolve("state").toString(), root.toString()))

    private val configuration = SqliteConfiguration()
    private val source = configuration.sidekickDataSource(config)
    private val jdbc = configuration.sidekickJdbcClient(source)
    private val transactionTemplate = configuration.sidekickTransactions(source)
    val inbox = SqliteInboxRepository(jdbc, transactionTemplate)
    val projects = SqliteProjectsRepository(jdbc)
    val sessions = SqliteSessionsRepository(jdbc)
    val subscriptions = SqliteSubscriptionsRepository(jdbc)
    val transactions = SqliteTransactionRunner(transactionTemplate)
    val taskRecorder =
        TaskRecorder(
            sessions,
            SqliteTasksRepository(jdbc),
            transactions,
        )

    fun committedSessionCount(): Int =
        jdbc.sql("SELECT COUNT(*) FROM sessions").query(Int::class.java).single()

    fun committedSessions(): List<Session> =
        jdbc
            .sql("SELECT id, uid, project_id, started_at FROM sessions ORDER BY id")
            .query { row, _ ->
                Session(
                    id = row.getLong("id"),
                    uid = row.getString("uid"),
                    projectId = row.getLong("project_id").takeUnless { row.wasNull() },
                    startedAt = Instant.parse(row.getString("started_at")),
                )
            }
            .list()

    fun committedTaskCount(): Int =
        jdbc.sql("SELECT COUNT(*) FROM tasks").query(Int::class.java).single()

    fun committedTasks(): List<Pair<Task, Session>> =
        jdbc
            .sql(
                """
                SELECT tasks.*, sessions.uid AS session_uid, sessions.project_id,
                       sessions.started_at AS session_started_at
                FROM tasks JOIN sessions ON tasks.session_id = sessions.id
                ORDER BY tasks.id
                """
                    .trimIndent()
            )
            .query { row, _ ->
                val task =
                    Task(
                        id = row.getLong("id"),
                        uid = row.getString("uid"),
                        sessionId = row.getLong("session_id"),
                        parentSessionId =
                            row.getLong("parent_session_id").takeUnless { row.wasNull() },
                        description = row.getString("description"),
                        subagentType = row.getString("subagent_type"),
                        prompt = row.getString("prompt"),
                        startedAt = Instant.parse(row.getString("started_at")),
                    )
                val session =
                    Session(
                        id = task.sessionId,
                        uid = row.getString("session_uid"),
                        projectId = row.getLong("project_id").takeUnless { row.wasNull() },
                        startedAt = Instant.parse(row.getString("session_started_at")),
                    )
                task to session
            }
            .list()
}
