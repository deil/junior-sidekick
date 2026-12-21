package com.github.uncomplexco.sidekick.adapters.chat

import com.github.uncomplexco.sidekick.adapters.slack.toConversationId
import com.github.uncomplexco.sidekick.application.chat.ChatConversationId
import com.github.uncomplexco.sidekick.application.chat.ChatConversationKind
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageType
import com.github.uncomplexco.sidekick.application.chat.subscriptionSource
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.core.SubscriptionSource
import com.slack.api.model.event.AppMentionEvent
import com.slack.api.model.event.MessageEvent
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.jupiter.api.Test

class SubscriptionSourcesTest {
    @Test
    fun `Slack root mention mid-thread mention and passive reply share the root source`() {
        val root = mention("C123", "1700000000.000001")
        val nested = mention("C123", "1700000000.000002", "1700000000.000001")
        val reply =
            MessageEvent().apply {
                channel = "C123"
                ts = "1700000000.000003"
                threadTs = "1700000000.000001"
            }

        val sources =
            listOf(
                root
                    .toConversationId()
                    .subscriptionSource(message(root.ts, IncomingMessageType.EXPLICIT_MENTION)),
                nested
                    .toConversationId()
                    .subscriptionSource(message(nested.ts, IncomingMessageType.EXPLICIT_MENTION)),
                reply
                    .toConversationId()
                    .subscriptionSource(message(reply.ts, IncomingMessageType.PASSIVE_MESSAGE)),
            )

        assertEquals(
            List(3) { SubscriptionSource("slack:Thread", "C123:1700000000.000001") },
            sources,
        )
    }

    @Test
    fun `Slack roots are distinct by both channel and timestamp`() {
        val roots =
            listOf(
                mention("C123", "1700000000.000001"),
                mention("C123", "1700000000.000002"),
                mention("C456", "1700000000.000001"),
            )

        val sources = roots.map { event ->
            event
                .toConversationId()
                .subscriptionSource(message(event.ts, IncomingMessageType.EXPLICIT_MENTION))
        }

        assertEquals(
            listOf(
                SubscriptionSource("slack:Thread", "C123:1700000000.000001"),
                SubscriptionSource("slack:Thread", "C123:1700000000.000002"),
                SubscriptionSource("slack:Thread", "C456:1700000000.000001"),
            ),
            sources,
        )
    }

    @Test
    fun `unthreaded Slack assistant messages share a source distinct from assistant threads`() {
        val dm = ChatConversationId("D123")
        val first = message("1700000000.000001", IncomingMessageType.ASSISTANT_MESSAGE)
        val second = message("1700000000.000002", IncomingMessageType.ASSISTANT_MESSAGE)
        val thread = dm.copy(threadId = "1700000000.000001")

        val sources =
            listOf(
                dm.subscriptionSource(first),
                dm.subscriptionSource(second),
                thread.subscriptionSource(second),
            )

        assertEquals(
            listOf(
                SubscriptionSource("slack:Thread", "D123:"),
                SubscriptionSource("slack:Thread", "D123:"),
                SubscriptionSource("slack:Thread", "D123:1700000000.000001"),
            ),
            sources,
        )
    }

    @Test
    fun `Discord thread messages and mentions use their thread channel instead of the guild channel`() {
        val first = ChatConversationId("100", "200", ChatPlatform.DISCORD)
        val second = ChatConversationId("100", "201", ChatPlatform.DISCORD)
        val mention = message("300", IncomingMessageType.EXPLICIT_MENTION)
        val reply = message("301", IncomingMessageType.PASSIVE_MESSAGE)
        val otherReply = message("302", IncomingMessageType.PASSIVE_MESSAGE)

        val sources =
            listOf(
                first.subscriptionSource(mention),
                first.subscriptionSource(reply),
                second.subscriptionSource(otherReply),
            )

        assertEquals(
            listOf(
                SubscriptionSource("discord:Thread", "200"),
                SubscriptionSource("discord:Thread", "200"),
                SubscriptionSource("discord:Thread", "201"),
            ),
            sources,
        )
    }

    @Test
    fun `Discord guild root mention and subsequent reply share the thread source`() {
        val guildChannel = ChatConversationId("100", platform = ChatPlatform.DISCORD)
        val threadChannel = ChatConversationId("100", "200", ChatPlatform.DISCORD)
        val root = message("200", IncomingMessageType.EXPLICIT_MENTION)
        val reply = message("300", IncomingMessageType.PASSIVE_MESSAGE)

        val sources =
            listOf(guildChannel.subscriptionSource(root), threadChannel.subscriptionSource(reply))

        assertEquals(List(2) { SubscriptionSource("discord:Thread", "200") }, sources)
    }

    @Test
    fun `Discord root mentions in the same guild channel get distinct thread sources`() {
        val channel = ChatConversationId("100", platform = ChatPlatform.DISCORD)
        val first = message("200", IncomingMessageType.EXPLICIT_MENTION)
        val second = message("201", IncomingMessageType.EXPLICIT_MENTION)

        val sources = listOf(channel.subscriptionSource(first), channel.subscriptionSource(second))

        assertEquals(
            listOf(
                SubscriptionSource("discord:Thread", "200"),
                SubscriptionSource("discord:Thread", "201"),
            ),
            sources,
        )
    }

    @Test
    fun `Discord unmentioned guild channel message has no subscription source`() {
        val channel = ChatConversationId("100", platform = ChatPlatform.DISCORD)
        val message = message("200", IncomingMessageType.PASSIVE_MESSAGE)

        val source = channel.subscriptionSource(message)

        assertNull(source)
    }

    @Test
    fun `Discord DM messages use the same DM channel source`() {
        val channel =
            ChatConversationId(
                "100",
                platform = ChatPlatform.DISCORD,
                kind = ChatConversationKind.DIRECT_MESSAGE,
            )
        val first = message("200", IncomingMessageType.ASSISTANT_MESSAGE)
        val second = message("201", IncomingMessageType.ASSISTANT_MESSAGE)

        val sources = listOf(channel.subscriptionSource(first), channel.subscriptionSource(second))

        assertEquals(List(2) { SubscriptionSource("discord:DM", "100") }, sources)
    }

    private fun mention(channelId: String, timestamp: String, rootTimestamp: String? = null) =
        AppMentionEvent().apply {
            channel = channelId
            ts = timestamp
            threadTs = rootTimestamp
        }

    private fun message(id: String, type: IncomingMessageType) =
        IncomingMessage(id, 0, MessageAuthor("user", "User"), "hello", type)
}
