package com.github.uncomplexco.sidekick.testing

import com.github.uncomplexco.sidekick.application.core.Session
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class InMemorySessionsRepositoryTest {
    private val sessions = InMemorySessionsRepository()
    private val startedAt = Instant.parse("2026-01-01T00:00:00Z")

    @Test
    fun `insert if absent stores a new row with its own ID`() {
        sessions.insert("channel:first", null, startedAt)

        val inserted = sessions.insertIfAbsent("channel:second", 42, startedAt)

        assertTrue(inserted)
        assertEquals(
            Session(2, "channel:second", 42, startedAt),
            sessions.findByUid("channel:second"),
        )
    }

    @Test
    fun `insert if absent preserves the existing row`() {
        val original = sessions.insert("channel:thread", 42, startedAt)

        val inserted = sessions.insertIfAbsent(original.uid, null, startedAt.plusSeconds(1))

        assertFalse(inserted)
        assertEquals(original, sessions.findByUid(original.uid))
    }

    @Test
    fun `strict insert rejects a duplicate and preserves the existing row`() {
        val original = sessions.insert("channel:thread", null, startedAt)

        assertFailsWith<IllegalStateException> {
            sessions.insert(original.uid, 42, startedAt.plusSeconds(1))
        }

        assertEquals(original, sessions.findByUid(original.uid))
    }
}
