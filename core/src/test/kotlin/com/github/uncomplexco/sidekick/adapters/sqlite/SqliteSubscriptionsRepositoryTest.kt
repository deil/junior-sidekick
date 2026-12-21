package com.github.uncomplexco.sidekick.adapters.sqlite

import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.core.SubscriptionSource
import java.nio.file.Path
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import org.sqlite.SQLiteErrorCode
import org.sqlite.SQLiteException

class SqliteSubscriptionsRepositoryTest {
    @TempDir lateinit var dir: Path
    private lateinit var jdbc: JdbcClient
    private lateinit var sessions: SqliteSessionsRepository
    private lateinit var subscriptions: SqliteSubscriptionsRepository

    @BeforeEach
    fun setUp() {
        val config = AgentConfig("Test", dir.resolve("state").toString(), dir.toString())
        val configuration = SqliteConfiguration()
        jdbc = configuration.sidekickJdbcClient(configuration.sidekickDataSource(config))
        sessions = SqliteSessionsRepository(jdbc)
        subscriptions = SqliteSubscriptionsRepository(jdbc)
    }

    @ParameterizedTest(name = "{0} exact retry returns false")
    @ValueSource(strings = ["slack:Thread", "discord:Thread", "discord:DM", "event:Issue"])
    fun `subscribing the same session and source is idempotent`(sourceType: String) {
        val source = SubscriptionSource(sourceType, "key")
        sessions.insert("session", null, Instant.EPOCH)
        subscriptions.subscribe("session", source)

        val inserted = subscriptions.subscribe("session", source)

        assertFalse(inserted)
        assertEquals(setOf("session"), subscriptions.findSessionUids(source))
        assertEquals(
            1,
            jdbc.sql("SELECT COUNT(*) FROM subscriptions").query(Int::class.java).single(),
        )
    }

    @ParameterizedTest(name = "{0} rejects a second session")
    @ValueSource(strings = ["slack:Thread", "discord:Thread", "discord:DM"])
    fun `subscribing a different session to the same chat source fails`(sourceType: String) {
        val source = SubscriptionSource(sourceType, "key")
        sessions.insert("original", null, Instant.EPOCH)
        sessions.insert("other", null, Instant.EPOCH)
        subscriptions.subscribe("original", source)

        val failure =
            assertFailsWith<DataAccessException> { subscriptions.subscribe("other", source) }

        assertEquals(
            SQLiteErrorCode.SQLITE_CONSTRAINT_UNIQUE,
            assertIs<SQLiteException>(failure.mostSpecificCause).resultCode,
        )
        assertEquals(setOf("original"), subscriptions.findSessionUids(source))
    }

    @Test
    fun `a nonchat source can subscribe multiple sessions`() {
        val source = SubscriptionSource("event:Issue", "key")
        sessions.insert("first", null, Instant.EPOCH)
        sessions.insert("second", null, Instant.EPOCH)
        subscriptions.subscribe("first", source)

        val inserted = subscriptions.subscribe("second", source)

        assertTrue(inserted)
        assertEquals(setOf("first", "second"), subscriptions.findSessionUids(source))
    }

    @Test
    fun `unsubscribe deletes only the exact association and leaves its session`() {
        val source = SubscriptionSource("event:Issue", "key")
        val otherKey = SubscriptionSource("event:Issue", "other-key")
        val otherType = SubscriptionSource("event:Review", "key")
        val session = sessions.insert("first", null, Instant.EPOCH)
        sessions.insert("second", null, Instant.EPOCH)
        subscriptions.subscribe("first", source)
        subscriptions.subscribe("second", source)
        subscriptions.subscribe("first", otherKey)
        subscriptions.subscribe("first", otherType)

        val removed = subscriptions.unsubscribe("first", source)

        assertTrue(removed)
        assertEquals(setOf("second"), subscriptions.findSessionUids(source))
        assertEquals(setOf("first"), subscriptions.findSessionUids(otherKey))
        assertEquals(setOf("first"), subscriptions.findSessionUids(otherType))
        assertEquals(
            3,
            jdbc.sql("SELECT COUNT(*) FROM subscriptions").query(Int::class.java).single(),
        )
        assertEquals(
            session.id,
            jdbc
                .sql("SELECT id FROM sessions WHERE uid = ?")
                .param("first")
                .query(Long::class.java)
                .single(),
        )
    }

    @Test
    fun `a session can resubscribe to the same chat source with the same UID`() {
        val source = SubscriptionSource("slack:Thread", "key")
        sessions.insert("session", null, Instant.EPOCH)
        subscriptions.subscribe("session", source)
        subscriptions.unsubscribe("session", source)

        val inserted = subscriptions.subscribe("session", source)

        assertTrue(inserted)
        assertEquals(setOf("session"), subscriptions.findSessionUids(source))
    }

    @Test
    fun `unsubscribing a session with no association returns false`() {
        val source = SubscriptionSource("slack:Thread", "key")
        sessions.insert("session", null, Instant.EPOCH)

        val removed = subscriptions.unsubscribe("session", source)

        assertFalse(removed)
        assertEquals(emptySet(), subscriptions.findSessionUids(source))
    }

    @Test
    fun `subscribing an unknown session fails`() {
        val source = SubscriptionSource("slack:Thread", "key")

        val failure =
            assertFailsWith<DataAccessException> { subscriptions.subscribe("unknown", source) }

        assertEquals(
            SQLiteErrorCode.SQLITE_CONSTRAINT_NOTNULL,
            assertIs<SQLiteException>(failure.mostSpecificCause).resultCode,
        )
        assertEquals(emptySet(), subscriptions.findSessionUids(source))
    }
}
