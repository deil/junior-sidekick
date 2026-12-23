package com.github.uncomplexco.sidekick.application.chat

import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.core.SubscriptionSource
import com.github.uncomplexco.sidekick.testing.InMemoryChatSessions
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class ChatSubscriptionsTest {
    private val records = InMemoryChatSessions()
    private val subscriptions = records.chatSubscriptions

    @Test
    fun `find returns the UID stored on a Discord source`() {
        val chatId = ChatConversationId("100", "200", ChatPlatform.DISCORD)
        records.sessions.insert("100:original", 42, Instant.EPOCH)
        records.subscriptions.subscribe("100:original", SubscriptionSource("discord:Thread", "200"))

        val conversation = subscriptions.find(chatId)

        assertEquals(ConversationId("100", "original"), conversation)
        assertNull(records.sessions.findByUid("100:200"))
    }

    @Test
    fun `find on an unlinked source does not create or subscribe a session`() {
        val chatId = ChatConversationId("C123", "thread")
        val existing = records.sessions.insert("C123:thread", 42, Instant.EPOCH)

        val conversation = subscriptions.find(chatId)

        assertNull(conversation)
        assertEquals(existing, records.sessions.findByUid("C123:thread"))
        assertEquals(
            emptySet(),
            records.subscriptions.findSessionUids(
                SubscriptionSource("slack:Thread", "C123:thread")
            ),
        )
    }

    @Test
    fun `subscribe creates a session for the project and links the chat source`() = runBlocking {
        val chatId = ChatConversationId("D123")
        val source = SubscriptionSource("slack:Thread", "D123:")

        val conversation = subscriptions.subscribe(chatId, 42)

        assertEquals(ConversationId("D123", ""), conversation)
        assertEquals(42L, assertNotNull(records.sessions.findByUid("D123:")).projectId)
        assertEquals(setOf("D123:"), records.subscriptions.findSessionUids(source))
    }

    @Test
    fun `repeated subscribe keeps the original session and project`() = runBlocking {
        val chatId = ChatConversationId("C123", "thread")
        val source = SubscriptionSource("slack:Thread", "C123:thread")
        val original = records.sessions.insert("C123:thread", 42, Instant.EPOCH)
        records.subscriptions.subscribe("C123:thread", source)

        val conversation = subscriptions.subscribe(chatId, 99)

        assertEquals(ConversationId("C123", "thread"), conversation)
        assertEquals(original, records.sessions.findByUid("C123:thread"))
        assertEquals(setOf("C123:thread"), records.subscriptions.findSessionUids(source))
    }

    @Test
    fun `unsubscribe removes the chat route to the stored UID and preserves other sources`() =
        runBlocking {
            val chatId = ChatConversationId("100", "200", ChatPlatform.DISCORD)
            val source = SubscriptionSource("discord:Thread", "200")
            val otherSource = SubscriptionSource("event:Issue", "200")
            val original = records.sessions.insert("100:original", 42, Instant.EPOCH)
            records.subscriptions.subscribe("100:original", source)
            records.subscriptions.subscribe("100:original", otherSource)

            val removed = subscriptions.unsubscribe(chatId)

            assertTrue(removed)
            assertEquals(emptySet(), records.subscriptions.findSessionUids(source))
            assertEquals(setOf("100:original"), records.subscriptions.findSessionUids(otherSource))
            assertEquals(original, records.sessions.findByUid("100:original"))
        }

    @Test
    fun `repeated unsubscribe returns false and leaves the session intact`() = runBlocking {
        val chatId = ChatConversationId("C123", "thread")
        val source = SubscriptionSource("slack:Thread", "C123:thread")
        val original = records.sessions.insert("C123:thread", 42, Instant.EPOCH)
        records.subscriptions.subscribe("C123:thread", source)
        assertTrue(subscriptions.unsubscribe(chatId))

        val removed = subscriptions.unsubscribe(chatId)

        assertFalse(removed)
        assertEquals(original, records.sessions.findByUid("C123:thread"))
        assertEquals(emptySet(), records.subscriptions.findSessionUids(source))
    }
}
