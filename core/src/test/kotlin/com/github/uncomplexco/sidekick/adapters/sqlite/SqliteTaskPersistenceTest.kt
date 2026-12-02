package com.github.uncomplexco.sidekick.adapters.sqlite

import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.core.Session
import com.github.uncomplexco.sidekick.application.core.Task
import com.github.uncomplexco.sidekick.testing.TaskPersistenceFixture
import java.nio.file.Path
import java.time.Instant
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import org.sqlite.SQLiteDataSource

class SqliteTaskPersistenceTest {
    @TempDir lateinit var dir: Path
    private val startedAt = Instant.parse("2026-12-02T09:00:00Z")

    @Test
    fun `migration preserves V12 task joins and labels historical sessions without runtime keys`() {
        val config = AgentConfig("Test", dir.resolve("state").toString(), dir.toString())
        val source =
            SQLiteDataSource().apply {
                url = "jdbc:sqlite:${config.stateDirectoryPath().resolve("sidekick.db")}"
            }
        Flyway.configure()
            .dataSource(source)
            .locations("classpath:db/sidekick")
            .table("sidekick_schema_history")
            .target("12")
            .load()
            .migrate()
        val jdbc = JdbcClient.create(source)
        jdbc
            .sql(
                """
                INSERT INTO projects (id, uid, adapter, name, external_ref_id, created_at)
                VALUES (41, 'C123', 'slack', 'Project name', 'C123', '2026-12-01T09:00:00Z')
                """
                    .trimIndent()
            )
            .update()
        jdbc
            .sql(
                """
                INSERT INTO sessions (id, project_id, started_at)
                VALUES (71, 41, '$startedAt'), (72, NULL, '$startedAt')
                """
                    .trimIndent()
            )
            .update()
        jdbc
            .sql(
                """
                INSERT INTO tasks (id, uid, session_id, description, subagent_type, prompt, started_at)
                VALUES (81, 'stored-task-1', 71, 'Find', 'general', 'Inspect', '$startedAt'),
                       (82, 'stored-task-2', 72, 'Review', 'general', 'Read', '$startedAt')
                """
                    .trimIndent()
            )
            .update()

        val persistence = TaskPersistenceFixture(config)

        assertEquals(2, persistence.committedSessionCount())
        assertEquals(
            listOf(
                Task(81, "stored-task-1", 71, null, "Find", "general", "Inspect", startedAt) to
                    Session(71, "legacy-session:71", 41, startedAt),
                Task(82, "stored-task-2", 72, null, "Review", "general", "Read", startedAt) to
                    Session(72, "legacy-session:72", null, startedAt),
            ),
            persistence.committedTasks(),
        )
        assertEquals(
            "C123",
            jdbc.sql("SELECT uid FROM projects WHERE id = 41").query(String::class.java).single(),
        )
        assertEquals(
            listOf("project_id -> projects.id"),
            foreignKeys(jdbc, "sessions"),
        )
        assertEquals(
            listOf("parent_session_id -> sessions.id", "session_id -> sessions.id"),
            foreignKeys(jdbc, "tasks"),
        )
    }

    @Test
    fun `duplicate uid rolls back the fresh session when its task insert fails`() = runBlocking {
        val persistence = TaskPersistenceFixture(dir)
        val taskRecorder = persistence.taskRecorder
        val uid = "task-33b5b0dc-8311-4835-8052-6d204536e12d"
        val first =
            taskRecorder.record(uid, "session-1", null, "Find", "general", "Inspect", startedAt)

        val error =
            assertFailsWith<DataAccessException> {
                taskRecorder.record(
                    uid,
                    "session-2",
                    null,
                    "Duplicate",
                    "general",
                    "Inspect again",
                    startedAt,
                )
            }

        assertContains(error.mostSpecificCause.message.orEmpty(), "tasks.uid")
        assertEquals(1, persistence.committedSessionCount())
        assertEquals(
            listOf(first to Session(first.sessionId, "session-1", null, startedAt)),
            persistence.committedTasks(),
        )
    }

    @Test
    fun `duplicate session uid rejects a new task without writing either row`() = runBlocking {
        val persistence = TaskPersistenceFixture(dir)
        val taskRecorder = persistence.taskRecorder
        val first =
            taskRecorder.record(
                "task-1",
                "session-1",
                null,
                "Find",
                "general",
                "Inspect",
                startedAt,
            )

        val error =
            assertFailsWith<DataAccessException> {
                taskRecorder.record(
                    "task-2",
                    "session-1",
                    null,
                    "Review",
                    "general",
                    "Inspect again",
                    startedAt,
                )
            }

        assertContains(error.mostSpecificCause.message.orEmpty(), "sessions.uid")
        assertEquals(1, persistence.committedSessionCount())
        assertEquals(
            listOf(first to Session(first.sessionId, "session-1", null, startedAt)),
            persistence.committedTasks(),
        )
    }

    @Test
    fun `session insert requires a uid`() {
        val config = AgentConfig("Test", dir.resolve("state").toString(), dir.toString())
        val jdbc = JdbcClient.create(SqliteConfiguration().sidekickDataSource(config))

        val error =
            assertFailsWith<DataAccessException> {
                jdbc
                    .sql("INSERT INTO sessions (started_at) VALUES (?)")
                    .param(startedAt.toString())
                    .update()
            }

        assertContains(
            error.mostSpecificCause.message.orEmpty(),
            "NOT NULL constraint failed: sessions.uid",
        )
    }

    private fun foreignKeys(jdbc: JdbcClient, table: String): List<String> =
        jdbc
            .sql("PRAGMA foreign_key_list($table)")
            .query { row, _ ->
                "${row.getString("from")} -> ${row.getString("table")}.${row.getString("to")}"
            }
            .list()
            .sorted()
}
