package com.github.uncomplexco.sidekick.adapters.chat

import com.github.uncomplexco.sidekick.adapters.slack.toConversationId
import com.github.uncomplexco.sidekick.application.chat.ChatConversationId
import com.github.uncomplexco.sidekick.application.chat.ChatConversationKind
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.IncomingBatch
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageType
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.core.SubscriptionSource
import com.github.uncomplexco.sidekick.application.turn.TurnAdmission
import com.github.uncomplexco.sidekick.application.turn.TurnAdmissionDecision
import com.github.uncomplexco.sidekick.testing.InMemoryChatSessions
import com.slack.api.model.event.AppMentionEvent
import com.slack.api.model.event.MessageEvent
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class SubscriptionSourcesTest {
    private val chatSessions = InMemoryChatSessions()
    private val admission = TurnAdmission(chatSessions.chatSubscriptions)

    @Test
    fun `Slack root mention mid-thread mention and passive reply share the root source`() =
        runBlocking {
            val root = mention("C123", "1700000000.000001")
            val nested = mention("C123", "1700000000.000002", "1700000000.000001")
            val reply =
                MessageEvent().apply {
                    channel = "C123"
                    ts = "1700000000.000003"
                    threadTs = "1700000000.000001"
                }
            subscribe(root.toConversationId(), root.ts)

            val mentioned = subscribe(nested.toConversationId(), nested.ts)
            val continued =
                admit(reply.toConversationId(), reply.ts, IncomingMessageType.PASSIVE_MESSAGE)

            assertEquals(ConversationId("C123", "1700000000.000001"), mentioned)
            assertEquals(
                mentioned,
                assertIs<TurnAdmissionDecision.Admitted>(continued).conversationId,
            )
            assertEquals(
                setOf("C123:1700000000.000001"),
                uids("slack:Thread", "C123:1700000000.000001"),
            )
        }

    @Test
    fun `Slack roots are distinct by both channel and timestamp`() = runBlocking {
        val first = mention("C123", "1700000000.000001")
        val second = mention("C123", "1700000000.000002")
        val other = mention("C456", "1700000000.000001")

        subscribe(first.toConversationId(), first.ts)
        subscribe(second.toConversationId(), second.ts)
        subscribe(other.toConversationId(), other.ts)

        assertEquals(
            setOf("C123:1700000000.000001"),
            uids("slack:Thread", "C123:1700000000.000001"),
        )
        assertEquals(
            setOf("C123:1700000000.000002"),
            uids("slack:Thread", "C123:1700000000.000002"),
        )
        assertEquals(
            setOf("C456:1700000000.000001"),
            uids("slack:Thread", "C456:1700000000.000001"),
        )
    }

    @Test
    fun `unthreaded Slack assistant messages share a source distinct from assistant threads`() =
        runBlocking {
            val dm = ChatConversationId("D123")
            val thread = dm.copy(threadId = "1700000000.000001")

            val first = subscribe(dm, "1700000000.000001", IncomingMessageType.ASSISTANT_MESSAGE)
            val second = subscribe(dm, "1700000000.000002", IncomingMessageType.ASSISTANT_MESSAGE)
            val threaded =
                subscribe(thread, "1700000000.000002", IncomingMessageType.ASSISTANT_MESSAGE)

            assertEquals(ConversationId("D123", ""), first)
            assertEquals(first, second)
            assertEquals(ConversationId("D123", "1700000000.000001"), threaded)
            assertEquals(setOf("D123:"), uids("slack:Thread", "D123:"))
            assertEquals(
                setOf("D123:1700000000.000001"),
                uids("slack:Thread", "D123:1700000000.000001"),
            )
        }

    @Test
    fun `Discord thread replies use their own thread channel as the source`() = runBlocking {
        val first = ChatConversationId("100", "200", ChatPlatform.DISCORD)
        val second = ChatConversationId("100", "201", ChatPlatform.DISCORD)
        subscribe(first, "300")
        subscribe(second, "301")

        val continued = admit(first, "302", IncomingMessageType.PASSIVE_MESSAGE)
        val other = admit(second, "303", IncomingMessageType.PASSIVE_MESSAGE)

        assertEquals(
            ConversationId("100", "200"),
            assertIs<TurnAdmissionDecision.Admitted>(continued).conversationId,
        )
        assertEquals(
            ConversationId("100", "201"),
            assertIs<TurnAdmissionDecision.Admitted>(other).conversationId,
        )
        assertEquals(setOf("100:200"), uids("discord:Thread", "200"))
        assertEquals(setOf("100:201"), uids("discord:Thread", "201"))
    }

    @Test
    fun `Discord guild root mention and subsequent reply share the thread source`() = runBlocking {
        val guildChannel = ChatConversationId("100", platform = ChatPlatform.DISCORD)
        val threadChannel = ChatConversationId("100", "200", ChatPlatform.DISCORD)
        subscribe(guildChannel, "200")

        val continued = admit(threadChannel, "300", IncomingMessageType.PASSIVE_MESSAGE)

        assertEquals(
            ConversationId("100", "200"),
            assertIs<TurnAdmissionDecision.Admitted>(continued).conversationId,
        )
        assertEquals(setOf("100:200"), uids("discord:Thread", "200"))
    }

    @Test
    fun `Discord root mentions in the same guild channel get distinct thread sources`() =
        runBlocking {
            val channel = ChatConversationId("100", platform = ChatPlatform.DISCORD)

            subscribe(channel, "200")
            subscribe(channel, "201")

            assertEquals(setOf("100:200"), uids("discord:Thread", "200"))
            assertEquals(setOf("100:201"), uids("discord:Thread", "201"))
        }

    @Test
    fun `Discord unmentioned guild channel message has no subscription source`() {
        val channel = ChatConversationId("100", platform = ChatPlatform.DISCORD)

        val decision = admit(channel, "200", IncomingMessageType.PASSIVE_MESSAGE)

        assertSame(TurnAdmissionDecision.Ignore, decision)
    }

    @Test
    fun `Discord DM messages use the same DM channel source`() = runBlocking {
        val channel =
            ChatConversationId(
                "100",
                platform = ChatPlatform.DISCORD,
                kind = ChatConversationKind.DIRECT_MESSAGE,
            )

        val first = subscribe(channel, "200", IncomingMessageType.ASSISTANT_MESSAGE)
        val second = subscribe(channel, "201", IncomingMessageType.ASSISTANT_MESSAGE)

        assertEquals(ConversationId("100", ""), first)
        assertEquals(first, second)
        assertEquals(setOf("100:"), uids("discord:DM", "100"))
    }

    private suspend fun subscribe(
        chatId: ChatConversationId,
        messageId: String,
        type: IncomingMessageType = IncomingMessageType.EXPLICIT_MENTION,
    ): ConversationId {
        val admitted = assertIs<TurnAdmissionDecision.Admitted>(admit(chatId, messageId, type))
        return chatSessions.chatSubscriptions.subscribe(admitted.subscriptionChatId, 1)
    }

    private fun admit(chatId: ChatConversationId, messageId: String, type: IncomingMessageType) =
        admission.admit(
            IncomingBatch(
                chatId,
                listOf(IncomingMessage(messageId, 0, MessageAuthor("user", "User"), "hello", type)),
            )
        )

    private fun uids(type: String, key: String): Set<String> =
        chatSessions.subscriptions.findSessionUids(SubscriptionSource(type, key))

    private fun mention(channelId: String, timestamp: String, rootTimestamp: String? = null) =
        AppMentionEvent().apply {
            channel = channelId
            ts = timestamp
            threadTs = rootTimestamp
        }
}
