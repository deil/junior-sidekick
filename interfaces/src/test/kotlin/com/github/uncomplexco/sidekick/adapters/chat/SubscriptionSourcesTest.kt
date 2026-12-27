package com.github.uncomplexco.sidekick.adapters.chat

import com.github.uncomplexco.sidekick.adapters.slack.toConversationId
import com.github.uncomplexco.sidekick.application.chat.ChannelVisibility
import com.github.uncomplexco.sidekick.application.chat.ChatChannelDetails
import com.github.uncomplexco.sidekick.application.chat.ChatConversationId
import com.github.uncomplexco.sidekick.application.chat.ChatConversationKind
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapterFactory
import com.github.uncomplexco.sidekick.application.chat.Inbox
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageType
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.core.Projects
import com.github.uncomplexco.sidekick.application.core.SubscriptionSource
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.testing.InMemoryChatSessions
import com.github.uncomplexco.sidekick.testing.InMemoryInboxRepository
import com.github.uncomplexco.sidekick.testing.InMemoryProjectsRepository
import com.github.uncomplexco.sidekick.testing.StubChatAdapter
import com.github.uncomplexco.sidekick.testing.chatEvent
import com.github.uncomplexco.sidekick.testing.usersService
import com.github.uncomplexco.sidekick.usecases.ReceiveChatMessageUsecase
import com.slack.api.model.event.AppMentionEvent
import com.slack.api.model.event.MessageEvent
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test

class SubscriptionSourcesTest {
    @Test
    fun `Slack root mention mid-thread mention and passive reply share the root source`() =
        subscriptionTest(ChatPlatform.SLACK) {
            val root = mention("C123", "1700000000.000001")
            val nested = mention("C123", "1700000000.000002", "1700000000.000001")
            val reply =
                MessageEvent().apply {
                    channel = "C123"
                    ts = "1700000000.000003"
                    threadTs = "1700000000.000001"
                }
            receiveEnqueued(root.toConversationId(), root.ts)

            val mentioned = receiveEnqueued(nested.toConversationId(), nested.ts)
            val continued =
                receive(reply.toConversationId(), reply.ts, IncomingMessageType.PASSIVE_MESSAGE)

            assertEquals(ConversationId("C123", "1700000000.000001"), mentioned)
            assertEquals(
                mentioned,
                assertIs<ReceiveChatMessageUsecase.Result.Enqueued>(continued).conversationId,
            )
            assertEquals(
                setOf("C123:1700000000.000001"),
                uids("slack:Thread", "C123:1700000000.000001"),
            )
        }

    @Test
    fun `Slack roots are distinct by both channel and timestamp`() =
        subscriptionTest(ChatPlatform.SLACK) {
            val first = mention("C123", "1700000000.000001")
            val second = mention("C123", "1700000000.000002")
            val other = mention("C456", "1700000000.000001")

            receiveEnqueued(first.toConversationId(), first.ts)
            receiveEnqueued(second.toConversationId(), second.ts)
            receiveEnqueued(other.toConversationId(), other.ts)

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
    fun `Slack assistant roots get distinct sources`() =
        subscriptionTest(ChatPlatform.SLACK, ChannelVisibility.DIRECT_MESSAGE) {
            val dm = ChatConversationId("D123")

            val first =
                receiveEnqueued(dm, "1700000000.000001", IncomingMessageType.ASSISTANT_MESSAGE)
            val second =
                receiveEnqueued(dm, "1700000000.000002", IncomingMessageType.ASSISTANT_MESSAGE)

            assertEquals(ConversationId("D123", "1700000000.000001"), first)
            assertEquals(ConversationId("D123", "1700000000.000002"), second)
            assertEquals(emptySet(), uids("slack:Thread", "D123:"))
            assertEquals(
                setOf("D123:1700000000.000001"),
                uids("slack:Thread", "D123:1700000000.000001"),
            )
            assertEquals(
                setOf("D123:1700000000.000002"),
                uids("slack:Thread", "D123:1700000000.000002"),
            )
        }

    @Test
    fun `Discord thread replies use their own thread channel as the source`() =
        subscriptionTest(ChatPlatform.DISCORD) {
            val first = ChatConversationId("100", "200", ChatPlatform.DISCORD)
            val second = ChatConversationId("100", "201", ChatPlatform.DISCORD)
            receiveEnqueued(first, "300")
            receiveEnqueued(second, "301")

            val continued = receive(first, "302", IncomingMessageType.PASSIVE_MESSAGE)
            val other = receive(second, "303", IncomingMessageType.PASSIVE_MESSAGE)

            assertEquals(
                ConversationId("100", "200"),
                assertIs<ReceiveChatMessageUsecase.Result.Enqueued>(continued).conversationId,
            )
            assertEquals(
                ConversationId("100", "201"),
                assertIs<ReceiveChatMessageUsecase.Result.Enqueued>(other).conversationId,
            )
            assertEquals(setOf("100:200"), uids("discord:Thread", "200"))
            assertEquals(setOf("100:201"), uids("discord:Thread", "201"))
        }

    @Test
    fun `Discord guild root mention and subsequent reply share the thread source`() =
        subscriptionTest(ChatPlatform.DISCORD) {
            val guildChannel = ChatConversationId("100", platform = ChatPlatform.DISCORD)
            val threadChannel = ChatConversationId("100", "200", ChatPlatform.DISCORD)
            receiveEnqueued(guildChannel, "200")

            val continued = receive(threadChannel, "300", IncomingMessageType.PASSIVE_MESSAGE)

            assertEquals(
                ConversationId("100", "200"),
                assertIs<ReceiveChatMessageUsecase.Result.Enqueued>(continued).conversationId,
            )
            assertEquals(setOf("100:200"), uids("discord:Thread", "200"))
        }

    @Test
    fun `Discord root mentions in the same guild channel get distinct thread sources`() =
        subscriptionTest(ChatPlatform.DISCORD) {
            val channel = ChatConversationId("100", platform = ChatPlatform.DISCORD)

            receiveEnqueued(channel, "200")
            receiveEnqueued(channel, "201")

            assertEquals(setOf("100:200"), uids("discord:Thread", "200"))
            assertEquals(setOf("100:201"), uids("discord:Thread", "201"))
        }

    @Test
    fun `Discord unmentioned guild channel message has no subscription source`() =
        subscriptionTest(ChatPlatform.DISCORD) {
            val channel = ChatConversationId("100", platform = ChatPlatform.DISCORD)

            val decision = receive(channel, "200", IncomingMessageType.PASSIVE_MESSAGE)
            awaitQueueIdle()

            assertSame(ReceiveChatMessageUsecase.Result.Ignored, decision)
            assertEquals(emptyList(), dispatchedIds.toList())
        }

    @Test
    fun `Discord DM messages use the same DM channel source`() =
        subscriptionTest(ChatPlatform.DISCORD, ChannelVisibility.DIRECT_MESSAGE) {
            val channel =
                ChatConversationId(
                    "100",
                    platform = ChatPlatform.DISCORD,
                    kind = ChatConversationKind.DIRECT_MESSAGE,
                )

            val first = receiveEnqueued(channel, "200", IncomingMessageType.ASSISTANT_MESSAGE)
            val second = receiveEnqueued(channel, "201", IncomingMessageType.ASSISTANT_MESSAGE)

            assertEquals(ConversationId("100", ""), first)
            assertEquals(first, second)
            assertEquals(setOf("100:"), uids("discord:DM", "100"))
        }

    private fun subscriptionTest(
        platform: ChatPlatform,
        visibility: ChannelVisibility = ChannelVisibility.PRIVATE,
        test: suspend Fixture.() -> Unit,
    ) = runBlocking {
        val scopeJob = SupervisorJob()
        try {
            val fixture = Fixture(platform, visibility, scopeJob)
            fixture.test()
            fixture.awaitQueueIdle()
        } finally {
            withTimeout(5_000) { scopeJob.cancelAndJoin() }
        }
    }

    private class Fixture(
        platform: ChatPlatform,
        visibility: ChannelVisibility,
        private val scopeJob: Job,
    ) {
        val dispatchedIds = ConcurrentLinkedQueue<String>()
        private val chatSessions = InMemoryChatSessions()
        private val projects = InMemoryProjectsRepository()
        private val chat =
            StubChatAdapter(platform = platform, channelLookup = { ChatChannelDetails(visibility) })
        private val inbox =
            Inbox(
                SidekickCoroutineScope(CoroutineScope(scopeJob)),
                InMemoryInboxRepository(chatSessions.sessions),
                chatSessions.sessions,
                projects,
                ChatPlatformAdapterFactory(listOf(chat)),
            ) { _, events, _, _ ->
                dispatchedIds.addAll(events.map { it.chatEvent().message.id })
            }
        private val usecase =
            ReceiveChatMessageUsecase(
                inbox,
                chatSessions.chatSubscriptions,
                Projects(projects, platform),
                usersService(),
                chat.turnFactory,
            )

        suspend fun receiveEnqueued(
            chatId: ChatConversationId,
            messageId: String,
            type: IncomingMessageType = IncomingMessageType.EXPLICIT_MENTION,
        ): ConversationId =
            assertIs<ReceiveChatMessageUsecase.Result.Enqueued>(receive(chatId, messageId, type))
                .conversationId

        suspend fun receive(
            chatId: ChatConversationId,
            messageId: String,
            type: IncomingMessageType,
        ): ReceiveChatMessageUsecase.Result =
            usecase.execute(
                ReceiveChatMessageUsecase.Command(
                    chatId,
                    IncomingMessage(messageId, 0, MessageAuthor("user", "User"), "hello", type),
                    chat,
                )
            )

        suspend fun awaitQueueIdle() {
            withTimeout(5_000) { scopeJob.children.toList().forEach { it.join() } }
        }

        fun uids(type: String, key: String): Set<String> =
            chatSessions.subscriptions.findSessionUids(SubscriptionSource(type, key))
    }

    private fun mention(channelId: String, timestamp: String, rootTimestamp: String? = null) =
        AppMentionEvent().apply {
            channel = channelId
            ts = timestamp
            threadTs = rootTimestamp
        }
}
