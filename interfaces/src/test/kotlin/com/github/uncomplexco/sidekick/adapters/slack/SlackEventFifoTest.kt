package com.github.uncomplexco.sidekick.adapters.slack

import com.github.uncomplexco.sidekick.application.chat.IncomingMessageType
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.ports.InboxItem
import com.slack.api.methods.response.conversations.ConversationsRepliesResponse
import com.slack.api.model.Message
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SlackEventFifoTest {
    @TempDir lateinit var dir: Path

    @Test
    fun `blocked author lookup preserves FIFO submission order and prompt transport ACK`() {
        // Arrange
        val slowLookupEntered = CountDownLatch(1)
        val allowSlowLookup = CountDownLatch(1)
        SlackSubsystemHarness(dir).use { harness ->
            harness.slack.userDetails = { userId ->
                if (userId == "U_SLOW_ORDER") {
                    slowLookupEntered.countDown()
                    assertTrue(allowSlowLookup.await(5, TimeUnit.SECONDS))
                }
                SlackSubsystemHarness.defaultSlackUser(userId)
            }

            // Act
            val ack1 =
                harness.publishAppMention(
                    channel = "C100",
                    threadTs = "1700000000.000",
                    ts = "1700000001.000",
                    user = "U_SLOW_ORDER",
                    text = "<@USIDEKICK> first",
                )
            assertTrue(slowLookupEntered.await(5, TimeUnit.SECONDS))
            val ack2 =
                harness.publishMessage(
                    channel = "C100",
                    threadTs = "1700000000.000",
                    ts = "1700000002.000",
                    user = "U_FAST_ORDER",
                    text = "second",
                )

            // Assert
            assertEquals(200, ack1.statusCode)
            assertEquals(200, ack2.statusCode)
            assertEquals(emptyList(), harness.enqueuedMessageIds)
            assertFalse("U_FAST_ORDER" in harness.slack.requestedUsers)

            allowSlowLookup.countDown()
            harness.awaitQueueIdle()
            assertEquals(listOf("1700000001.000", "1700000002.000"), harness.enqueuedMessageIds)
        }
    }

    @Test
    fun `assistant messages look up thread context and share the global FIFO with file shares`() {
        // Arrange
        val slowLookupEntered = CountDownLatch(1)
        val allowSlowLookup = CountDownLatch(1)
        SlackSubsystemHarness(dir).use { harness ->
            harness.slack.threadReplies = { assistantContextReplies() }
            harness.slack.userDetails = { userId ->
                if (userId == "U_ASSIST_SLOW") {
                    slowLookupEntered.countDown()
                    assertTrue(allowSlowLookup.await(5, TimeUnit.SECONDS))
                }
                SlackSubsystemHarness.defaultSlackUser(userId)
            }

            // Act
            val ack1 =
                harness.publishAssistantMessage(
                    channel = "D200",
                    threadTs = "1700000010.000",
                    ts = "1700000011.000",
                    user = "U_ASSIST_SLOW",
                    text = "assistant first",
                )
            assertTrue(slowLookupEntered.await(5, TimeUnit.SECONDS))
            val ack2 =
                harness.publishAssistantFileShare(
                    channel = "D200",
                    threadTs = "1700000010.000",
                    ts = "1700000012.000",
                    user = "U_ASSIST_FILE",
                    text = "assistant file",
                    fileId = "F1",
                )
            val ack3 =
                harness.publishFileShare(
                    channel = "C200",
                    ts = "1700000013.000",
                    user = "U_CHANNEL_FILE",
                    text = "<@USIDEKICK> channel file",
                    fileId = "F2",
                )

            // Assert
            assertEquals(listOf(200, 200, 200), listOf(ack1, ack2, ack3).map { it.statusCode })
            assertEquals(emptyList(), harness.enqueuedMessageIds)
            assertTrue(("D200" to "1700000010.000") in harness.slack.requestedThreadReplies)

            allowSlowLookup.countDown()
            harness.awaitQueueIdle()
            val recorded = harness.enqueued.map { it.event.message }
            assertEquals(
                listOf("1700000011.000", "1700000012.000", "1700000013.000"),
                recorded.map { it.id },
            )
            assertEquals(
                listOf(
                    IncomingMessageType.ASSISTANT_MESSAGE,
                    IncomingMessageType.ASSISTANT_MESSAGE,
                    IncomingMessageType.EXPLICIT_MENTION,
                ),
                recorded.map { it.type },
            )
            assertEquals(listOf("F1"), recorded[1].files.map { it.id })
            assertEquals(listOf("F2"), recorded[2].files.map { it.id })
        }
    }

    @Test
    fun `stop event returns prompt ACK and waits behind a blocked message lookup in the FIFO`() {
        // Arrange
        val slowLookupEntered = CountDownLatch(1)
        val allowSlowLookup = CountDownLatch(1)
        val turnStarted = CompletableDeferred<Unit>()
        val finishTurn = CompletableDeferred<Unit>()
        var stopRequested: () -> Boolean = { false }
        val drained = CompletableDeferred<List<InboxItem>>()
        SlackSubsystemHarness(dir) { session, _, _, inbox ->
                val sessionUid = session.lockKey()
                stopRequested = { inbox.stopRequested(sessionUid) }
                turnStarted.complete(Unit)
                finishTurn.await()
                drained.complete(inbox.drain(sessionUid))
            }
            .use { harness ->
                harness.slack.userDetails = { userId ->
                    if (userId == "U_STOP_SLOW") {
                        slowLookupEntered.countDown()
                        assertTrue(allowSlowLookup.await(5, TimeUnit.SECONDS))
                    }
                    SlackSubsystemHarness.defaultSlackUser(userId)
                }
                val ackInitial =
                    harness.publishAssistantMessage(
                        channel = "D300",
                        threadTs = "1700000020.000",
                        ts = "1700000020.001",
                        user = "U_STOP_INIT",
                        text = "long task",
                    )
                await(turnStarted)

                // Act
                val ackBlocked =
                    harness.publishAssistantMessage(
                        channel = "D300",
                        threadTs = "1700000020.000",
                        ts = "1700000021.000",
                        user = "U_STOP_SLOW",
                        text = "queued before stop",
                    )
                assertTrue(slowLookupEntered.await(5, TimeUnit.SECONDS))
                val ackStop =
                    harness.publishStop(
                        channel = "D300",
                        threadTs = "1700000020.000",
                        eventTs = "1700000022.000",
                        user = "U_STOP_SLOW",
                    )

                // Assert
                assertEquals(
                    listOf(200, 200, 200),
                    listOf(ackInitial, ackBlocked, ackStop).map { it.statusCode },
                )
                assertFalse(stopRequested())

                allowSlowLookup.countDown()
                harness.awaitFifo()
                assertEquals(listOf("1700000020.001", "1700000021.000"), harness.enqueuedMessageIds)
                assertTrue(stopRequested())
                finishTurn.complete(Unit)
                harness.awaitQueueIdle()
                assertEquals(emptyList(), runBlocking { withTimeout(5_000) { drained.await() } })
            }
    }

    @Test
    fun `agent execution stays independent of the Slack event FIFO`() {
        // Arrange
        val turn1Started = CompletableDeferred<ConversationId>()
        val turn2Started = CompletableDeferred<ConversationId>()
        val finishTurn1 = CompletableDeferred<Unit>()
        val turns =
            listOf<suspend (ConversationId) -> Unit>(
                    { conversationId ->
                        turn1Started.complete(conversationId)
                        finishTurn1.await()
                    },
                    { conversationId -> turn2Started.complete(conversationId) },
                )
                .iterator()
        SlackSubsystemHarness(dir) { conversationId, _, _, _ -> turns.next()(conversationId) }
            .use { harness ->
                // Act
                val ack1 =
                    harness.publishAppMention(
                        channel = "C400",
                        ts = "1700000031.000",
                        user = "U_IND_1",
                        text = "<@USIDEKICK> first",
                    )
                val firstConversation = await(turn1Started)
                val ack2 =
                    harness.publishAppMention(
                        channel = "C401",
                        ts = "1700000032.000",
                        user = "U_IND_2",
                        text = "<@USIDEKICK> second",
                    )

                // Assert
                assertEquals(200, ack1.statusCode)
                assertEquals(200, ack2.statusCode)
                assertEquals(ConversationId("C400", "1700000031.000"), firstConversation)
                assertEquals(ConversationId("C401", "1700000032.000"), await(turn2Started))
                finishTurn1.complete(Unit)
                harness.awaitQueueIdle()
            }
    }

    @Test
    fun `failed standard event does not break following events in the FIFO`() {
        // Arrange
        SlackSubsystemHarness(dir).use { harness ->
            harness.slack.userDetails = { userId ->
                if (userId == "U_FAIL_STD") throw IOException("users.info failed")
                SlackSubsystemHarness.defaultSlackUser(userId)
            }

            // Act
            val ack1 =
                harness.publishAppMention(
                    channel = "C500",
                    ts = "1700000041.000",
                    user = "U_FAIL_STD",
                    text = "<@USIDEKICK> broken",
                )
            val ack2 =
                harness.publishAppMention(
                    channel = "C500",
                    ts = "1700000042.000",
                    user = "U_OK_STD",
                    text = "<@USIDEKICK> works",
                )
            harness.awaitQueueIdle()

            // Assert
            assertEquals(200, ack1.statusCode)
            assertEquals(200, ack2.statusCode)
            assertEquals(listOf("1700000042.000"), harness.enqueuedMessageIds)
            assertEquals(
                listOf("1700000042.000"),
                harness.dispatched.single().messages.map { it.id },
            )
        }
    }

    @Test
    fun `failed assistant event does not break following events in the FIFO`() {
        // Arrange
        SlackSubsystemHarness(dir).use { harness ->
            harness.slack.userDetails = { userId ->
                if (userId == "U_FAIL_ASSIST") throw IOException("assistant lookup failed")
                SlackSubsystemHarness.defaultSlackUser(userId)
            }

            // Act
            val ack1 =
                harness.publishAssistantMessage(
                    channel = "D600",
                    threadTs = "1700000050.000",
                    ts = "1700000051.000",
                    user = "U_FAIL_ASSIST",
                    text = "broken",
                )
            val ack2 =
                harness.publishAssistantMessage(
                    channel = "D600",
                    threadTs = "1700000050.000",
                    ts = "1700000052.000",
                    user = "U_OK_ASSIST",
                    text = "works",
                )
            harness.awaitQueueIdle()

            // Assert
            assertEquals(200, ack1.statusCode)
            assertEquals(200, ack2.statusCode)
            assertEquals(listOf("1700000052.000"), harness.enqueuedMessageIds)
            assertEquals(
                listOf("1700000052.000"),
                harness.dispatched.single().messages.map { it.id },
            )
        }
    }

    @Test
    fun `app home stays outside the live message FIFO`() {
        // Arrange
        val slowLookupEntered = CountDownLatch(1)
        val allowSlowLookup = CountDownLatch(1)
        SlackSubsystemHarness(dir).use { harness ->
            harness.slack.userDetails = { userId ->
                if (userId == "U_HOME_SLOW") {
                    slowLookupEntered.countDown()
                    assertTrue(allowSlowLookup.await(5, TimeUnit.SECONDS))
                }
                SlackSubsystemHarness.defaultSlackUser(userId)
            }

            try {
                // Act
                val ackMessage =
                    harness.publishAppMention(
                        channel = "C700",
                        ts = "1700000061.000",
                        user = "U_HOME_SLOW",
                        text = "<@USIDEKICK> hold fifo",
                    )
                assertTrue(slowLookupEntered.await(5, TimeUnit.SECONDS))
                val ackHome = harness.publishAppHomeOpened(user = "U_VIEWER")
                await(harness.slack.viewPublished)

                // Assert
                assertEquals(200, ackMessage.statusCode)
                assertEquals(200, ackHome.statusCode)
                assertEquals(listOf("U_VIEWER"), harness.slack.views.map { it.userId })
                assertEquals(emptyList(), harness.enqueuedMessageIds)
            } finally {
                allowSlowLookup.countDown()
            }
        }
    }

    companion object {
        private fun assistantContextReplies() =
            ConversationsRepliesResponse().apply {
                isOk = true
                messages =
                    listOf(
                        Message().apply {
                            user = "USIDEKICK"
                            ts = "1700000010.001"
                            text = "Hi"
                            metadata =
                                Message.Metadata.builder()
                                    .eventType("assistant_thread")
                                    .eventPayload(mapOf("channelId" to "C_CTX", "teamId" to "T123"))
                                    .build()
                        }
                    )
            }

        private fun <T> await(signal: CompletableDeferred<T>): T = runBlocking {
            withTimeout(5_000) { signal.await() }
        }
    }
}
