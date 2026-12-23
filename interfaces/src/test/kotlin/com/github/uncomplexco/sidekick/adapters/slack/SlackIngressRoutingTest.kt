package com.github.uncomplexco.sidekick.adapters.slack

import com.github.uncomplexco.sidekick.application.chat.ChatConversationId
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageType
import com.github.uncomplexco.sidekick.application.chat.SteeringInbox
import com.github.uncomplexco.sidekick.application.chat.SteeringInput
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.core.ProjectType
import com.slack.api.methods.response.conversations.ConversationsInfoResponse
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SlackIngressRoutingTest {
    @TempDir lateinit var dir: Path

    @Test
    fun `root channel mention creates project, session, subscription, author, and routes to queue`() {
        SlackSubsystemHarness(dir).use { slack ->
            val ack =
                slack.publishAppMention(
                    channel = "C100",
                    ts = "1700000001.000",
                    text = "<@USIDEKICK> deploy status",
                    user = "U_ALICE",
                )
            slack.awaitQueueIdle()

            assertEquals(200, ack.statusCode)
            val project = assertNotNull(slack.project("C100"))
            assertEquals("channel-C100", project.name)
            val session = assertNotNull(slack.session("C100:1700000001.000"))
            assertEquals(project.id, session.projectId)
            assertEquals(
                setOf("C100:1700000001.000"),
                slack.subscribedUids("C100", "1700000001.000"),
            )
            assertEquals("u_alice@example.com", slack.user("U_ALICE")?.email)
            val batch = slack.dispatched.single()
            assertEquals(ConversationId("C100", "1700000001.000"), batch.conversationId)
            assertEquals(ChatConversationId("C100", null), batch.chatConversationId)
            assertEquals(listOf("1700000001.000"), batch.messages.map { it.id })
            assertEquals(
                listOf(IncomingMessageType.EXPLICIT_MENTION),
                batch.messages.map { it.type },
            )
        }
    }

    @Test
    fun `passive thread follow-up continues the existing session and records its author`() {
        SlackSubsystemHarness(dir).use { slack ->
            slack.publishAppMention(
                channel = "C100",
                ts = "1700000001.000",
                text = "<@USIDEKICK> deploy status",
                user = "U_ALICE",
            )
            slack.awaitQueueIdle()
            val originalSession = assertNotNull(slack.session("C100:1700000001.000"))

            slack.publishMessage(
                channel = "C100",
                threadTs = "1700000001.000",
                ts = "1700000002.000",
                text = "and check staging",
                user = "U_BOB",
            )
            slack.awaitQueueIdle()

            assertEquals(originalSession, slack.session("C100:1700000001.000"))
            assertEquals("u_bob@example.com", slack.user("U_BOB")?.email)
            val followUp = slack.dispatched.last()
            assertEquals(ConversationId("C100", "1700000001.000"), followUp.conversationId)
            assertEquals(ChatConversationId("C100", "1700000001.000"), followUp.chatConversationId)
            assertEquals(listOf("1700000002.000"), followUp.messages.map { it.id })
            assertEquals(
                listOf(IncomingMessageType.PASSIVE_MESSAGE),
                followUp.messages.map { it.type },
            )
        }
    }

    @Test
    fun `passive channel root is ignored silently`() {
        SlackSubsystemHarness(dir).use { slack ->
            val ack =
                slack.publishMessage(
                    channel = "C100",
                    ts = "1700000001.000",
                    text = "chatter",
                    user = "U_ALICE",
                )
            slack.awaitQueueIdle()

            assertEquals(200, ack.statusCode)
            assertNull(slack.project("C100"))
            assertNull(slack.session("C100:1700000001.000"))
            assertNull(slack.user("U_ALICE"))
            assertEquals(emptyList(), slack.enqueued)
            assertEquals(emptyList(), slack.dispatched)
            assertEquals(emptyList(), slack.replies)
        }
    }

    @Test
    fun `passive unsubscribe text in an unsubscribed thread is ignored silently`() {
        SlackSubsystemHarness(dir).use { slack ->
            val ack =
                slack.publishMessage(
                    channel = "C100",
                    threadTs = "1700000099.000",
                    ts = "1700000099.001",
                    text = "unsubscribe",
                    user = "U_BOB",
                )
            slack.awaitQueueIdle()

            assertEquals(200, ack.statusCode)
            assertNull(slack.project("C100"))
            assertNull(slack.session("C100:1700000099.000"))
            assertNull(slack.user("U_BOB"))
            assertEquals(emptyList(), slack.enqueued)
            assertEquals(emptyList(), slack.dispatched)
            assertEquals(emptyList(), slack.replies)
        }
    }

    @Test
    fun `passive file share with unsubscribe text queues the file and keeps the route`() {
        SlackSubsystemHarness(dir).use { slack ->
            subscribeToFileShareThread(slack)

            val ack =
                slack.publishFileShare(
                    channel = "C200",
                    threadTs = "1700000010.000",
                    ts = "1700000012.000",
                    text = "unsubscribe",
                    fileId = "F_PASSIVE",
                )
            slack.awaitQueueIdle()

            assertEquals(200, ack.statusCode)
            assertEquals(
                setOf("C200:1700000010.000"),
                slack.subscribedUids("C200", "1700000010.000"),
            )
            assertEquals(emptyList(), slack.replies)
            assertEquals(listOf("1700000011.000", "1700000012.000"), slack.enqueuedMessageIds)
            val fileShare = slack.dispatched.last().messages.single()
            assertEquals("1700000012.000", fileShare.id)
            assertEquals(IncomingMessageType.PASSIVE_MESSAGE, fileShare.type)
            assertEquals(listOf("F_PASSIVE"), fileShare.files.map { it.id })
        }
    }

    @Test
    fun `file share with an explicit unsubscribe mention removes the route and acknowledges`() {
        SlackSubsystemHarness(dir).use { slack ->
            subscribeToFileShareThread(slack)

            val ack =
                slack.publishFileShare(
                    channel = "C200",
                    threadTs = "1700000010.000",
                    ts = "1700000013.000",
                    text = "please <@USIDEKICK> stop replying",
                    fileId = "F_MENTION_UNSUB",
                )
            slack.awaitQueueIdle()

            assertEquals(200, ack.statusCode)
            assertEquals(emptySet(), slack.subscribedUids("C200", "1700000010.000"))
            assertEquals(listOf("Unsubscribed. Mention me to resume"), slack.replies)
            assertEquals(listOf("1700000011.000"), slack.enqueuedMessageIds)
            assertEquals("1700000011.000", slack.dispatched.single().messages.single().id)
        }
    }

    @Test
    fun `ordinary explicit mention in a file share subscribes the thread and queues the file`() {
        SlackSubsystemHarness(dir).use { slack ->
            val ack =
                slack.publishFileShare(
                    channel = "C200",
                    threadTs = "1700000020.000",
                    ts = "1700000021.000",
                    text = "please <@USIDEKICK> inspect this",
                    fileId = "F_MENTION_WORK",
                )
            slack.awaitQueueIdle()

            assertEquals(200, ack.statusCode)
            assertEquals(
                setOf("C200:1700000020.000"),
                slack.subscribedUids("C200", "1700000020.000"),
            )
            assertEquals(emptyList(), slack.replies)
            assertEquals(listOf("1700000021.000"), slack.enqueuedMessageIds)
            val mentionFile = slack.dispatched.single().messages.single()
            assertEquals(IncomingMessageType.EXPLICIT_MENTION, mentionFile.type)
            assertEquals(listOf("F_MENTION_WORK"), mentionFile.files.map { it.id })
        }
    }

    @Test
    fun `duplicate app mention delivery is acknowledged twice and queues one message`() {
        SlackSubsystemHarness(dir).use { slack ->
            fun publishMention() =
                slack.publishAppMention(
                    channel = "C100",
                    ts = "1700000001.000",
                    text = "<@USIDEKICK> deploy status",
                )

            val firstAck = publishMention()
            val duplicateAck = publishMention()
            slack.awaitQueueIdle()

            assertEquals(listOf(200, 200), listOf(firstAck.statusCode, duplicateAck.statusCode))
            assertEquals(listOf("1700000001.000"), slack.enqueuedMessageIds)
            assertEquals("1700000001.000", slack.dispatched.single().messages.single().id)
        }
    }

    @Test
    fun `channel discovery failure acknowledges the mention without creating a route or queuing work`() {
        SlackSubsystemHarness(dir).use { slack ->
            slack.slack.channelDetails = {
                ConversationsInfoResponse().apply {
                    isOk = false
                    error = "channel_not_found"
                }
            }

            val ack =
                slack.publishAppMention(
                    channel = "C100",
                    ts = "1700000001.000",
                    text = "<@USIDEKICK> deploy status",
                    user = "U_ALICE",
                )
            slack.awaitQueueIdle()

            assertEquals(200, ack.statusCode)
            assertEquals(listOf("C100"), slack.slack.requestedChannels)
            assertNull(slack.project("C100"))
            assertNull(slack.session("C100:1700000001.000"))
            assertEquals(emptySet(), slack.subscribedUids("C100", "1700000001.000"))
            assertNull(slack.user("U_ALICE"))
            assertEquals(emptyList(), slack.enqueued)
            assertEquals(emptyList(), slack.dispatched)
            assertEquals(emptyList(), slack.replies)
        }
    }

    @Test
    fun `assistant DM messages with unsubscribe text stay subscribed and route normally`() {
        SlackSubsystemHarness(dir).use { slack ->
            slack.publishAssistantMessage(
                channel = "D300",
                threadTs = "1700000020.000",
                ts = "1700000021.000",
                text = "stop replying",
                user = "U_ALICE",
            )
            slack.publishAssistantFileShare(
                channel = "D300",
                threadTs = "1700000020.000",
                ts = "1700000022.000",
                text = "<@USIDEKICK> unsubscribe",
                fileId = "F_DM",
                user = "U_ALICE",
            )
            slack.awaitQueueIdle()

            assertEquals(ProjectType.DM, slack.project("D300")?.type)
            assertEquals(
                setOf("D300:1700000020.000"),
                slack.subscribedUids("D300", "1700000020.000"),
            )
            assertEquals(emptyList(), slack.replies)
            assertEquals(listOf("1700000021.000", "1700000022.000"), slack.enqueuedMessageIds)
            assertEquals(
                listOf(
                    IncomingMessageType.ASSISTANT_MESSAGE,
                    IncomingMessageType.ASSISTANT_MESSAGE,
                ),
                slack.enqueued.map { it.message.type },
            )
            assertEquals(listOf("F_DM"), slack.enqueued.last().message.files.map { it.id })
        }
    }

    @Test
    fun `thread reply steers the active root mention without starting another turn`() {
        val steering = SteeringScript()
        SlackSubsystemHarness(dir) { _, _, _, inbox -> steering.runBatch(inbox) }
            .use { slack ->
                val root = "1700000025.000"
                val reply = "1700000026.000"
                slack.publishAppMention("C400", root, "<@USIDEKICK> start")
                await(steering.turnStarted)

                slack.publishMessage("C400", reply, "clarification", threadTs = root)
                slack.awaitFifo()
                steering.allowDrain.complete(Unit)
                slack.awaitQueueIdle()

                assertEquals(listOf(reply), steering.steeredIds)
                val batch = slack.dispatched.single()
                assertEquals(ConversationId("C400", root), batch.conversationId)
                assertEquals(ChatConversationId("C400"), batch.chatConversationId)
                assertEquals(listOf(root), batch.messages.map { it.id })
            }
    }

    @Test
    fun `passive bare unsubscribe and don't reply during an active turn steer normally and keep the route`() {
        val steering = SteeringScript()
        SlackSubsystemHarness(dir) { _, _, _, inbox -> steering.runBatch(inbox) }
            .use { slack ->
                slack.publishAppMention(
                    channel = "C400",
                    threadTs = "1700000030.000",
                    ts = "1700000031.000",
                    text = "<@USIDEKICK> start",
                )
                await(steering.turnStarted)

                slack.publishMessage(
                    channel = "C400",
                    threadTs = "1700000030.000",
                    ts = "1700000032.000",
                    text = "unsubscribe",
                )
                slack.publishMessage(
                    channel = "C400",
                    threadTs = "1700000030.000",
                    ts = "1700000033.000",
                    text = "don't reply",
                )
                slack.awaitFifo()
                val routeDuringSteering = slack.subscribedUids("C400", "1700000030.000")

                steering.allowDrain.complete(Unit)
                slack.awaitQueueIdle()

                slack.publishMessage(
                    channel = "C400",
                    threadTs = "1700000030.000",
                    ts = "1700000034.000",
                    text = "still listening",
                )
                slack.awaitQueueIdle()

                assertEquals(setOf("C400:1700000030.000"), routeDuringSteering)
                assertEquals(
                    setOf("C400:1700000030.000"),
                    slack.subscribedUids("C400", "1700000030.000"),
                )
                assertEquals(listOf("1700000032.000", "1700000033.000"), steering.steeredIds)
                assertEquals(
                    listOf(listOf("1700000031.000"), listOf("1700000034.000")),
                    slack.dispatched.map { it.messages.map { msg -> msg.id } },
                )
                assertEquals(emptyList(), slack.replies)
            }
    }

    @Test
    fun `explicit non-leading unsubscribe while work is pending removes link immediately, keeps prior work, ignores follow-ups, and mention resumes same session`() {
        val steering = SteeringScript()
        SlackSubsystemHarness(dir) { _, _, _, inbox -> steering.runBatch(inbox) }
            .use { slack ->
                slack.publishAppMention(
                    channel = "C500",
                    threadTs = "1700000040.000",
                    ts = "1700000041.000",
                    text = "<@USIDEKICK> start",
                )
                await(steering.turnStarted)
                val originalSession = assertNotNull(slack.session("C500:1700000040.000"))

                slack.publishMessage(
                    channel = "C500",
                    threadTs = "1700000040.000",
                    ts = "1700000042.000",
                    text = "accepted before unsub",
                )
                slack.publishAppMention(
                    channel = "C500",
                    threadTs = "1700000040.000",
                    ts = "1700000043.000",
                    text = "hey please <@USIDEKICK> unsubscribe",
                )
                slack.awaitFifo()
                val routeRightAfterUnsub = slack.subscribedUids("C500", "1700000040.000")
                val repliesRightAfterUnsub = slack.replies

                slack.publishMessage(
                    channel = "C500",
                    threadTs = "1700000040.000",
                    ts = "1700000044.000",
                    text = "ignored after unsub",
                )
                slack.awaitFifo()

                steering.allowDrain.complete(Unit)
                slack.awaitQueueIdle()

                slack.publishAppMention(
                    channel = "C500",
                    threadTs = "1700000040.000",
                    ts = "1700000045.000",
                    text = "<@USIDEKICK> resume",
                )
                slack.awaitQueueIdle()

                assertEquals(emptySet(), routeRightAfterUnsub)
                assertEquals(listOf("Unsubscribed. Mention me to resume"), repliesRightAfterUnsub)
                assertEquals(listOf("1700000042.000"), steering.steeredIds)
                assertEquals(originalSession, slack.session("C500:1700000040.000"))
                assertEquals(
                    setOf("C500:1700000040.000"),
                    slack.subscribedUids("C500", "1700000040.000"),
                )
                assertEquals(
                    listOf("1700000041.000", "1700000042.000", "1700000045.000"),
                    slack.enqueuedMessageIds,
                )
                assertEquals(
                    listOf(listOf("1700000041.000"), listOf("1700000045.000")),
                    slack.dispatched.map { it.messages.map { msg -> msg.id } },
                )
            }
    }

    @Test
    fun `explicit unsubscribe without an existing link still acknowledges with no project, session, user, or queue entry`() {
        SlackSubsystemHarness(dir).use { slack ->
            val ack =
                slack.publishAppMention(
                    channel = "C600",
                    ts = "1700000051.000",
                    text = "<@USIDEKICK> unsubscribe",
                    user = "U_NEW",
                )
            slack.awaitQueueIdle()

            assertEquals(200, ack.statusCode)
            assertEquals(listOf("Unsubscribed. Mention me to resume"), slack.replies)
            assertNull(slack.project("C600"))
            assertNull(slack.session("C600:1700000051.000"))
            assertEquals(emptySet(), slack.subscribedUids("C600", "1700000051.000"))
            assertNull(slack.user("U_NEW"))
            assertEquals(emptyList(), slack.enqueued)
            assertEquals(emptyList(), slack.dispatched)
        }
    }

    private fun subscribeToFileShareThread(slack: SlackSubsystemHarness) {
        slack.publishAppMention(
            channel = "C200",
            threadTs = "1700000010.000",
            ts = "1700000011.000",
            text = "<@USIDEKICK> start",
        )
        slack.awaitQueueIdle()
        assertEquals(setOf("C200:1700000010.000"), slack.subscribedUids("C200", "1700000010.000"))
    }

    private class SteeringScript {
        val turnStarted = CompletableDeferred<Unit>()
        val allowDrain = CompletableDeferred<Unit>()
        var steeredIds = emptyList<String>()
            private set

        private val batches =
            listOf<suspend (SteeringInbox) -> Unit>(
                    { inbox ->
                        turnStarted.complete(Unit)
                        allowDrain.await()
                        steeredIds =
                            assertIs<SteeringInput.Messages>(inbox.drain()).messages.map { it.id }
                    },
                    {},
                )
                .iterator()

        suspend fun runBatch(inbox: SteeringInbox) = batches.next()(inbox)
    }

    private fun await(signal: CompletableDeferred<Unit>) = runBlocking {
        withTimeout(5_000) { signal.await() }
    }
}
