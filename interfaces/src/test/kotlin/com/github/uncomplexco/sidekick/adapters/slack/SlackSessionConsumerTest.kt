package com.github.uncomplexco.sidekick.adapters.slack

import com.github.uncomplexco.sidekick.application.agent.AgentResponse
import com.github.uncomplexco.sidekick.application.chat.ChatConversationId
import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.chat.SteeringInbox
import com.github.uncomplexco.sidekick.application.chat.SteeringInput
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertIs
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
        SlackSubsystemHarness(dir) { _, _, chat, inbox -> turns.run(chat, inbox) }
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
        SlackSubsystemHarness(dir) { _, _, chat, inbox -> turns.run(chat, inbox) }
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
    fun `steering preserves enqueue order when Slack delivers a root mention between thread replies`() {
        val turns = ControlledTurns()
        SlackSubsystemHarness(dir) { _, _, chat, inbox -> turns.run(chat, inbox) }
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

        suspend fun run(chat: ChatPlatformAdapter, inbox: SteeringInbox) {
            val turn = RunningTurn(inbox)
            started.send(turn)
            chat.delivery.deliver(AgentResponse(turn.answer.await()))
            turn.replied.complete(Unit)
        }

        fun next(): RunningTurn = runBlocking { withTimeout(5_000) { started.receive() } }
    }

    private class RunningTurn(private val inbox: SteeringInbox) {
        val answer = CompletableDeferred<String>()
        val replied = CompletableDeferred<Unit>()

        fun drainIds(): List<String> = runBlocking {
            withTimeout(5_000) {
                assertIs<SteeringInput.Messages>(inbox.drain()).messages.map { it.id }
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
