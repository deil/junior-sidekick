package com.github.uncomplexco.sidekick.adapters.slack

import com.github.uncomplexco.sidekick.application.agent.AgentResponse
import com.github.uncomplexco.sidekick.application.chat.ChatConversationId
import com.github.uncomplexco.sidekick.application.chat.Inbox
import com.github.uncomplexco.sidekick.application.chat.OutputChannel
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.testing.chatEvent
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SlackSessionConsumerTest {
    @TempDir lateinit var dir: Path

    @Test
    fun `another session replies while a root and its thread stay serialized`() {
        val turns = ControlledTurns()
        SlackSubsystemHarness(dir) { session, events, chat, inbox ->
                turns.run(
                    turnFactory.interactive(chat.platform, events.first().chatEvent()),
                    inbox,
                    session.lockKey(),
                )
            }
            .use { slack ->
                // Arrange
                val root = "1700000100.000"
                val threadMention = "1700000100.001"
                val followUp = "1700000100.002"
                val independentRoot = "1700000100.003"
                slack.publishAppMention(
                    "C100",
                    threadMention,
                    "<@USIDEKICK> start",
                    threadTs = root,
                )
                val first = turns.next()

                // Act
                val rootAck =
                    slack.publishAppMention("C100", root, "<@USIDEKICK> original question")
                val followUpAck =
                    slack.publishMessage("C100", followUp, "follow up", threadTs = root)
                val independentAck =
                    slack.publishAppMention(
                        "C100",
                        independentRoot,
                        "<@USIDEKICK> separate question",
                    )
                val independent = turns.next()
                independent.reply("Independent answer")
                val repliesWhileBlocked = slack.slack.replies.map { it.threadTs }
                first.reply("First answer")
                turns.next().reply("Follow-up answer")
                slack.awaitQueueIdle()

                // Assert
                assertEquals(
                    listOf(200, 200, 200),
                    listOf(rootAck.statusCode, followUpAck.statusCode, independentAck.statusCode),
                )
                assertEquals(listOf(independentRoot), repliesWhileBlocked)
                assertEquals(
                    listOf(
                        ConversationId("C100", root) to listOf(threadMention),
                        ConversationId("C100", independentRoot) to listOf(independentRoot),
                        ConversationId("C100", root) to listOf(root, followUp),
                    ),
                    slack.dispatched.map { it.conversationId to it.messages.map { msg -> msg.id } },
                )
            }
    }

    @Test
    fun `messages after the final steering drain form one reply in the next turn`() {
        val turns = ControlledTurns()
        SlackSubsystemHarness(dir) { session, events, chat, inbox ->
                turns.run(
                    turnFactory.interactive(chat.platform, events.first().chatEvent()),
                    inbox,
                    session.lockKey(),
                )
            }
            .use { slack ->
                // Arrange
                val root = "1700000110.000"
                val clarification = "1700000110.001"
                val lateFirst = "1700000110.003"
                val lateSecond = "1700000110.002"
                slack.publishAppMention("C110", root, "<@USIDEKICK> start")
                val first = turns.next()
                slack.publishMessage("C110", clarification, "clarification", threadTs = root)
                slack.awaitFifo()
                val steered = first.drainIds()

                // Act
                val firstAck =
                    slack.publishMessage("C110", lateFirst, "next request", threadTs = root)
                val secondAck =
                    slack.publishMessage("C110", lateSecond, "more details", threadTs = root)
                slack.awaitFifo()
                first.reply("First answer")
                turns.next().reply("Next answer")
                slack.awaitQueueIdle()

                // Assert
                assertEquals(listOf(200, 200), listOf(firstAck.statusCode, secondAck.statusCode))
                assertEquals(listOf(clarification), steered)
                assertEquals(
                    listOf(listOf(root), listOf(lateFirst, lateSecond)),
                    slack.dispatched.map { it.messages.map { msg -> msg.id } },
                )
                assertEquals(
                    ChatConversationId("C110", root),
                    slack.dispatched.last().chatConversationId,
                )
                assertEquals(
                    listOf(
                        Triple("C110", root, "First answer"),
                        Triple("C110", root, "Next answer"),
                    ),
                    slack.slack.replies.map { Triple(it.channel, it.threadTs, it.text) },
                )
            }
    }

    @Test
    fun `overlapping turns edit only their own progress message`() {
        val turns = ControlledTurns()
        val firstRoot = "1700000110.000"
        val secondRoot = "1700000111.000"
        SlackSubsystemHarness(dir) { session, events, chat, inbox ->
                val turn = turnFactory.interactive(chat.platform, events.first().chatEvent())
                turn.lifecycle.begin()
                try {
                    turn.lifecycle.reportStatus("Starting ${session.threadId}")
                    turn.lifecycle.reportStatus("Working ${session.threadId}")
                    turns.run(turn, inbox, session.lockKey())
                } finally {
                    turn.lifecycle.end()
                }
            }
            .use { slack ->
                slack.publishAppMention("C110", firstRoot, "<@USIDEKICK> first request")
                val first = turns.next()

                val ack = slack.publishAppMention("C110", secondRoot, "<@USIDEKICK> second request")
                val second = turns.next()
                val progressPosts = slack.slack.replies
                val progressEdits = slack.slack.edits
                second.reply("Second answer")
                first.reply("First answer")
                slack.awaitQueueIdle()

                assertEquals(200, ack.statusCode)
                assertEquals(
                    listOf(
                        firstRoot to "Starting $firstRoot",
                        secondRoot to "Starting $secondRoot",
                    ),
                    progressPosts.map { it.threadTs to it.text },
                )
                assertEquals(
                    listOf(
                        Triple("C110", "1700000001.000", "Working $firstRoot"),
                        Triple("C110", "1700000002.000", "Working $secondRoot"),
                    ),
                    progressEdits.map { Triple(it.channel, it.ts, it.text) },
                )
            }
    }

    @Test
    fun `DM thread replies steer and continue the root session`() {
        val turns = ControlledTurns()
        SlackSubsystemHarness(dir) { session, events, chat, inbox ->
                turns.run(
                    turnFactory.interactive(chat.platform, events.first().chatEvent()),
                    inbox,
                    session.lockKey(),
                )
            }
            .use { slack ->
                val dm = "D110"
                val root = "1700000110.000"
                val clarification = "1700000110.001"
                val lateFirst = "1700000110.003"
                val lateSecond = "1700000110.002"
                slack.publishMessage(dm, root, "Start the work", channelType = "im")
                val first = turns.next()

                val steeringAck =
                    slack.publishAssistantMessage(dm, root, clarification, "Clarification")
                slack.awaitFifo()
                val steered = first.drainIds()
                val nextAck = slack.publishAssistantMessage(dm, root, lateFirst, "Next request")
                val detailsAck = slack.publishAssistantMessage(dm, root, lateSecond, "More details")
                slack.awaitFifo()
                first.reply("First answer")
                turns.next().reply("Next answer")
                slack.awaitQueueIdle()

                assertEquals(
                    listOf(200, 200, 200),
                    listOf(steeringAck, nextAck, detailsAck).map { it.statusCode },
                )
                assertEquals(setOf("$dm:$root"), slack.subscribedUids(dm, root))
                assertEquals(listOf(clarification), steered)
                assertEquals(
                    listOf(
                        ConversationId(dm, root) to listOf(root),
                        ConversationId(dm, root) to listOf(lateFirst, lateSecond),
                    ),
                    slack.dispatched.map { it.conversationId to it.messages.map { msg -> msg.id } },
                )
                assertEquals(
                    listOf(Triple(dm, root, "First answer"), Triple(dm, root, "Next answer")),
                    slack.slack.replies.map { Triple(it.channel, it.threadTs, it.text) },
                )
            }
    }

    @Test
    fun `second DM root replies independently while the first root is running`() {
        val turns = ControlledTurns()
        SlackSubsystemHarness(dir) { session, events, chat, inbox ->
                turns.run(
                    turnFactory.interactive(chat.platform, events.first().chatEvent()),
                    inbox,
                    session.lockKey(),
                )
            }
            .use { slack ->
                val dm = "D110"
                val firstRoot = "1700000110.000"
                val secondRoot = "1700000111.000"
                slack.publishMessage(dm, firstRoot, "First request", channelType = "im")
                val first = turns.next()

                val ack = slack.publishMessage(dm, secondRoot, "Second request", channelType = "im")
                turns.next().reply("Second answer")
                val repliesWhileFirstRunning = slack.slack.replies.map { it.threadTs }
                val steered = first.drainIds()
                first.reply("First answer")
                slack.awaitQueueIdle()

                assertEquals(200, ack.statusCode)
                assertEquals(emptyList(), steered)
                assertEquals(listOf(secondRoot), repliesWhileFirstRunning)
                assertEquals(
                    listOf(
                        ConversationId(dm, firstRoot) to listOf(firstRoot),
                        ConversationId(dm, secondRoot) to listOf(secondRoot),
                    ),
                    slack.dispatched.map { it.conversationId to it.messages.map { msg -> msg.id } },
                )
                assertEquals(
                    listOf(
                        Triple(dm, secondRoot, "Second answer"),
                        Triple(dm, firstRoot, "First answer"),
                    ),
                    slack.slack.replies.map { Triple(it.channel, it.threadTs, it.text) },
                )
            }
    }

    @Test
    fun `steering preserves enqueue order when Slack delivers a root mention between thread replies`() {
        val turns = ControlledTurns()
        SlackSubsystemHarness(dir) { session, events, chat, inbox ->
                turns.run(
                    turnFactory.interactive(chat.platform, events.first().chatEvent()),
                    inbox,
                    session.lockKey(),
                )
            }
            .use { slack ->
                // Arrange: A thread mention arrives before the event for the original root mention.
                val root = "1700000120.000"
                val threadMention = "1700000120.001"
                val firstReply = "1700000120.002"
                val secondReply = "1700000120.003"
                slack.publishAppMention(
                    "C120",
                    threadMention,
                    "<@USIDEKICK> start",
                    threadTs = root,
                )
                val first = turns.next()

                // Act
                val firstAck =
                    slack.publishMessage("C120", firstReply, "first reply", threadTs = root)
                val rootAck = slack.publishAppMention("C120", root, "<@USIDEKICK> original request")
                val secondAck =
                    slack.publishMessage("C120", secondReply, "second reply", threadTs = root)
                slack.awaitFifo()
                val steered = first.drainIds()
                first.reply("One answer")
                slack.awaitQueueIdle()

                // Assert
                assertEquals(
                    listOf(200, 200, 200),
                    listOf(firstAck.statusCode, rootAck.statusCode, secondAck.statusCode),
                )
                assertEquals(listOf(firstReply, root, secondReply), steered)
                assertEquals(
                    listOf(threadMention),
                    slack.dispatched.single().messages.map { it.id },
                )
            }
    }

    private class ControlledTurns {
        private val started = Channel<RunningTurn>(Channel.UNLIMITED)

        suspend fun run(output: OutputChannel, inbox: Inbox, sessionUid: String) {
            val turn = RunningTurn(inbox, sessionUid)
            started.send(turn)
            output.delivery.deliver(AgentResponse(turn.answer.await()))
            turn.replied.complete(Unit)
        }

        fun next(): RunningTurn = runBlocking { withTimeout(5_000) { started.receive() } }
    }

    private class RunningTurn(private val inbox: Inbox, private val sessionUid: String) {
        val answer = CompletableDeferred<String>()
        val replied = CompletableDeferred<Unit>()

        fun drainIds(): List<String> = runBlocking {
            withTimeout(5_000) {
                inbox.drain(sessionUid).map { it.chatEvent().message.id }
            }
        }

        fun reply(text: String) = runBlocking {
            withTimeout(5_000) {
                answer.complete(text)
                replied.await()
            }
        }
    }
}
