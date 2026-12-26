package com.github.uncomplexco.sidekick.adapters.slack

import com.github.uncomplexco.sidekick.application.chat.ChatMessage
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.conversation.SessionMessageRole
import com.github.uncomplexco.sidekick.application.conversation.SessionMessageRole.ASSISTANT
import com.github.uncomplexco.sidekick.application.conversation.SessionMessageRole.USER
import com.github.uncomplexco.sidekick.testing.chatEvent
import com.slack.api.methods.response.conversations.ConversationsRepliesResponse
import com.slack.api.model.BotProfile
import com.slack.api.model.Message
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

class SlackThreadHistoryTest {
    @TempDir lateinit var dir: Path

    @ParameterizedTest(name = "{0}")
    @MethodSource("authorScenarios")
    fun `signed thread history attributes one message`(
        scenario: String,
        message: Message,
        expectedRole: SessionMessageRole,
        expectedAuthor: MessageAuthor?,
    ) {
        val actual = loadHistory(message).messages.single()

        assertEquals(expectedRole to expectedAuthor, actual.role to actual.author, scenario)
    }

    @Test
    fun `signed thread mention requests history for its exact channel and root`() {
        val history = loadHistory(historyMessage().apply { user = "U_HISTORY" })

        assertEquals(listOf(CHANNEL to ROOT), history.requests)
    }

    @Test
    fun `signed thread mention is excluded from its loaded history`() {
        val root = historyMessage().apply { user = "U_HISTORY" }
        val live = historyMessage(INPUT).apply { user = "U_ALICE" }

        val history = loadHistory(root, live)

        assertEquals(listOf(ROOT), history.messages.map { it.id })
    }

    private fun loadHistory(vararg replies: Message): HistoryRead {
        val loaded = CompletableDeferred<List<ChatMessage>>()
        val harness =
            SlackSubsystemHarness(dir) { session, events, chat, _ ->
                loaded.complete(chat.loadHistory(events.single().chatEvent(), session))
            }
        return harness.use {
            it.slack.threadReplies = {
                ConversationsRepliesResponse().apply {
                    isOk = true
                    messages = replies.toList()
                }
            }

            val ack = it.publishAppMention(CHANNEL, INPUT, "<@USIDEKICK> help", threadTs = ROOT)
            it.awaitQueueIdle()

            assertEquals(200, ack.statusCode)
            val history = runBlocking { withTimeout(5_000) { loaded.await() } }
            HistoryRead(history, it.slack.requestedThreadReplies)
        }
    }

    private data class HistoryRead(
        val messages: List<ChatMessage>,
        val requests: List<Pair<String, String>>,
    )

    private companion object {
        const val CHANNEL = "C123"
        const val ROOT = "1700000000.000"
        const val INPUT = "1700000007.000"

        @JvmStatic
        fun authorScenarios() =
            listOf(
                Arguments.of(
                    "human history resolves the Slack user name",
                    historyMessage().apply { user = "U_HISTORY" },
                    USER,
                    MessageAuthor("U_HISTORY", "User U_HISTORY"),
                ),
                Arguments.of(
                    "Sidekick history is attributed as assistant by startup bot ID",
                    historyMessage().apply { botId = "B123" },
                    ASSISTANT,
                    null,
                ),
                Arguments.of(
                    "Sidekick history is attributed as assistant by user ID",
                    historyMessage().apply { user = "USIDEKICK" },
                    ASSISTANT,
                    null,
                ),
                Arguments.of(
                    "external bot history without a user keeps the bot ID and profile name",
                    historyMessage().apply {
                        botId = "BDEPLOY"
                        botProfile = BotProfile().apply { name = "Deploy Bot" }
                    },
                    USER,
                    MessageAuthor("BDEPLOY", "Deploy Bot"),
                ),
                Arguments.of(
                    "external bot history without a profile uses its message username",
                    historyMessage().apply {
                        botId = "BHOOK"
                        username = "webhook"
                    },
                    USER,
                    MessageAuthor("BHOOK", "webhook"),
                ),
                Arguments.of(
                    "unnamed external bot history uses its bot ID as its name",
                    historyMessage().apply { botId = "BUNKNOWN" },
                    USER,
                    MessageAuthor("BUNKNOWN", "BUNKNOWN"),
                ),
                Arguments.of(
                    "external bot history with a user ID keeps that ID and the profile name",
                    historyMessage().apply {
                        botId = "BBUILD"
                        user = "UBUILD"
                        botProfile = BotProfile().apply { name = "Build Bot" }
                    },
                    USER,
                    MessageAuthor("UBUILD", "Build Bot"),
                ),
            )

        private fun historyMessage(ts: String = ROOT) =
            Message().apply {
                this.ts = ts
                text = "History message"
            }
    }
}
