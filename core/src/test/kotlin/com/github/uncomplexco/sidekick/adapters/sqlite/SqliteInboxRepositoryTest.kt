package com.github.uncomplexco.sidekick.adapters.sqlite

import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.core.Project
import java.nio.file.Path
import java.time.Instant
import java.time.format.DateTimeParseException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.sqlite.SQLiteDataSource

class SqliteInboxRepositoryTest {
    @TempDir lateinit var dir: Path

    private val configuration = SqliteConfiguration()
    private val config
        get() = AgentConfig("Sidekick", dir.resolve("state").toString(), dir.toString())

    private val startedAt = Instant.parse("2026-01-01T00:00:00Z")
    private val source by lazy { configuration.sidekickDataSource(config) }
    private val jdbc by lazy { configuration.sidekickJdbcClient(source) }
    private val sessions by lazy { SqliteSessionsRepository(jdbc) }

    private fun inbox(dataSource: SQLiteDataSource = source) =
        SqliteInboxRepository(
            configuration.sidekickJdbcClient(dataSource),
            configuration.sidekickTransactions(dataSource),
        )

    private fun createProject(): Long {
        val projects = SqliteProjectsRepository(jdbc)
        projects.addIfAbsent(
            Project("project", ChatPlatform.SLACK, "Project", "channel", startedAt)
        )
        return assertNotNull(projects.findByUid("project")?.id)
    }

    @Test
    fun `reopened inbox drains mixed types in insertion order from a project-backed session`() =
        runBlocking {
            val session = sessions.insert("project-session", createProject(), startedAt)
            val inbox = inbox()
            val objectPayload = Json.parseToJsonElement("""{"values":["text",true,42,null,{}]}""")
            val numberPayload = Json.parseToJsonElement("123456789012345678901234567890")
            inbox.enqueue(session.uid, "zeta", objectPayload)
            val later = Instant.parse("9999-01-01T00:00:00Z")
            jdbc.sql("UPDATE inbox_items SET queued_at = ?").param(later.toString()).update()
            val before = Instant.now()
            inbox.enqueue(session.uid, "alpha", numberPayload)
            inbox.enqueue(session.uid, "zeta", JsonNull)
            val after = Instant.now()
            val reopenedSource = configuration.sidekickDataSource(config)
            val reopened = inbox(reopenedSource)
            val reopenedJdbc = configuration.sidekickJdbcClient(reopenedSource)
            val expected =
                listOf("zeta" to objectPayload, "alpha" to numberPayload, "zeta" to JsonNull)

            val enqueued =
                reopenedJdbc
                    .sql(
                        "SELECT type, payload_json FROM inbox_items WHERE session_id = ? ORDER BY id"
                    )
                    .param(session.id)
                    .query { row, _ ->
                        row.getString("type") to
                            Json.parseToJsonElement(row.getString("payload_json"))
                    }
                    .list()
            assertEquals(expected, enqueued)

            val items = reopened.drain(session.uid)

            assertEquals(expected, items.map { it.type to it.payload })
            assertEquals(later, items[0].queuedAt)
            assertTrue(items[1].queuedAt in before..after)
            val remaining =
                reopenedJdbc
                    .sql("SELECT count(*) FROM inbox_items WHERE session_id = ?")
                    .param(session.id)
                    .query(Int::class.java)
                    .single()
            assertEquals(0, remaining)
        }

    @Test
    fun `draining a projectless session preserves another session's items`() = runBlocking {
        val projectless = sessions.insert("projectless-session", null, startedAt)
        val other = sessions.insert("project-session", createProject(), startedAt)
        val inbox = inbox()
        inbox.enqueue(other.uid, "event", JsonPrimitive("other"))
        inbox.enqueue(projectless.uid, "event", JsonPrimitive("mine"))

        val items = inbox.drain(projectless.uid)

        assertEquals(JsonPrimitive("mine"), items.single().payload)
        val remaining =
            jdbc
                .sql("SELECT session_id, payload_json FROM inbox_items")
                .query { row, _ ->
                    row.getLong("session_id") to
                        Json.parseToJsonElement(row.getString("payload_json"))
                }
                .list()
        assertEquals(listOf(other.id to JsonPrimitive("other")), remaining)
    }

    @Test
    fun `enqueue for an unknown session fails without creating a session or item`() = runBlocking {
        val inbox = inbox()

        val failure =
            assertFailsWith<IllegalStateException> {
                inbox.enqueue("missing-session", "event", JsonNull)
            }

        assertEquals("Unknown session UID: missing-session", failure.message)
        assertEquals(0, jdbc.sql("SELECT count(*) FROM sessions").query(Int::class.java).single())
        assertEquals(
            0,
            jdbc.sql("SELECT count(*) FROM inbox_items").query(Int::class.java).single(),
        )
    }

    @Test
    fun `drain rolls back every deletion if an item cannot be decoded`() = runBlocking {
        val session = sessions.insert("session", null, startedAt)
        val inbox = inbox()
        inbox.enqueue(session.uid, "valid", JsonNull)
        inbox.enqueue(session.uid, "invalid", JsonNull)
        jdbc.sql("UPDATE inbox_items SET queued_at = 'invalid' WHERE type = 'invalid'").update()

        assertFailsWith<DateTimeParseException> { inbox.drain(session.uid) }

        val remaining =
            jdbc.sql("SELECT type FROM inbox_items ORDER BY id").query(String::class.java).list()
        assertEquals(listOf("valid", "invalid"), remaining)
    }
}
