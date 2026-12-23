package com.github.uncomplexco.sidekick.adapters.sqlite

import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.core.Project
import com.github.uncomplexco.sidekick.application.core.Session
import com.github.uncomplexco.sidekick.testing.TaskPersistenceFixture
import com.github.uncomplexco.sidekick.testing.sqliteProjectsRepository
import java.nio.file.Path
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.dao.DataAccessException
import org.sqlite.SQLiteErrorCode
import org.sqlite.SQLiteException

class SqliteSessionsRepositoryTest {
    @TempDir lateinit var dir: Path

    private val startedAt = Instant.parse("2026-01-01T00:00:00Z")

    @Test
    fun `strict insert rejects a duplicate UID`() {
        val persistence = TaskPersistenceFixture(dir)
        val original = persistence.sessions.insert("channel:thread", null, startedAt)

        val failure =
            assertFailsWith<DataAccessException> {
                persistence.sessions.insert("channel:thread", null, startedAt.plusSeconds(1))
            }

        assertEquals(
            SQLiteErrorCode.SQLITE_CONSTRAINT_UNIQUE,
            assertIs<SQLiteException>(failure.mostSpecificCause).resultCode,
        )
        assertEquals(listOf(original), persistence.committedSessions())
    }

    @Test
    fun `insert if absent returns false and preserves the whole existing row`() {
        val config = AgentConfig("Sidekick", dir.resolve("state").toString(), dir.toString())
        val persistence = TaskPersistenceFixture(config)
        val projects = sqliteProjectsRepository(config)
        projects.addIfAbsent(
            Project(
                "original-channel",
                ChatPlatform.SLACK,
                "Original",
                "original-channel",
                startedAt,
            )
        )
        projects.addIfAbsent(
            Project("other-channel", ChatPlatform.SLACK, "Other", "other-channel", startedAt)
        )
        val originalProjectId = assertNotNull(projects.findByUid("original-channel")?.id)
        val otherProjectId = assertNotNull(projects.findByUid("other-channel")?.id)
        persistence.sessions.insert("original-channel:thread", originalProjectId, startedAt)
        val original = persistence.committedSessions().single()

        val inserted =
            persistence.sessions.insertIfAbsent(
                "original-channel:thread",
                otherProjectId,
                startedAt.plusSeconds(1),
            )

        assertFalse(inserted)
        assertEquals(listOf(original), persistence.committedSessions())
    }

    @Test
    fun `insert if absent returns true and commits a new row`() {
        val persistence = TaskPersistenceFixture(dir)

        val inserted = persistence.sessions.insertIfAbsent("channel:thread", null, startedAt)

        assertTrue(inserted)
        val committed = persistence.committedSessions().single()
        assertEquals(Session(committed.id, "channel:thread", null, startedAt), committed)
    }
}
