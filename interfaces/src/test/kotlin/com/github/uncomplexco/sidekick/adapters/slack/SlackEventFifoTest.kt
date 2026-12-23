package com.github.uncomplexco.sidekick.adapters.slack

import com.github.uncomplexco.sidekick.adapters.chat.ChatUiRenderer
import com.github.uncomplexco.sidekick.adapters.files.FilesystemConversationStateStore
import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.agent.AgentResponse
import com.github.uncomplexco.sidekick.application.agent.AgentTurnExecutor
import com.github.uncomplexco.sidekick.application.agent.TurnExecutionResult
import com.github.uncomplexco.sidekick.application.chat.BatchKey
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageQueue
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageType
import com.github.uncomplexco.sidekick.application.context.ProjectContexts
import com.github.uncomplexco.sidekick.application.context.SessionContextCompactor
import com.github.uncomplexco.sidekick.application.conversation.SessionManager
import com.github.uncomplexco.sidekick.application.runtime.SharedContext
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.application.stats.AgentStats
import com.github.uncomplexco.sidekick.application.stats.AgentUsageStats
import com.github.uncomplexco.sidekick.application.turn.DeterministicParticipationClassifier
import com.github.uncomplexco.sidekick.application.turn.LlmParticipationClassifier
import com.github.uncomplexco.sidekick.application.turn.TurnCoordinator
import com.github.uncomplexco.sidekick.application.turn.TurnParticipation
import com.github.uncomplexco.sidekick.application.utils.ImageSummarizer
import com.github.uncomplexco.sidekick.ports.IncomingMessagesRepository
import com.github.uncomplexco.sidekick.testing.InMemoryChatSessions
import com.github.uncomplexco.sidekick.testing.InMemoryIncomingMessagesRepository
import com.github.uncomplexco.sidekick.testing.StubSkillsCatalog
import com.github.uncomplexco.sidekick.testing.projectsService
import com.github.uncomplexco.sidekick.testing.usersService
import com.github.uncomplexco.sidekick.testing.virtualPathsFactory
import com.github.uncomplexco.sidekick.usecases.ReceiveChatMessageUsecase
import com.slack.api.Slack
import com.slack.api.app_backend.SlackSignature
import com.slack.api.bolt.AppConfig
import com.slack.api.bolt.request.RequestHeaders
import com.slack.api.bolt.request.builtin.EventRequest
import com.slack.api.bolt.response.Response
import com.slack.api.methods.response.conversations.ConversationsInfoResponse
import com.slack.api.methods.response.conversations.ConversationsRepliesResponse
import com.slack.api.methods.response.users.UsersInfoResponse
import com.slack.api.model.Conversation
import com.slack.api.model.Message
import com.slack.api.model.User
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.mock

class SlackEventFifoTest {
    @TempDir lateinit var dir: Path

    @BeforeEach
    fun clearCacheBefore() {
        usernamesCache.clear()
    }

    @AfterEach
    fun clearCacheAfter() {
        usernamesCache.clear()
    }

    @Test
    fun `blocked author lookup preserves FIFO submission order and prompt transport ACK`() {
        // Arrange
        val slowLookupEntered = CountDownLatch(1)
        val allowSlowLookup = CountDownLatch(1)
        Fixture(dir).use { fixture ->
            fixture.slack.userDetails = { userId ->
                if (userId == "U_SLOW_ORDER") {
                    slowLookupEntered.countDown()
                    assertTrue(allowSlowLookup.await(5, TimeUnit.SECONDS))
                }
                okUser(userId)
            }

            // Act
            val ack1 =
                fixture.send(
                    appMentionJson(
                        channel = "C100",
                        threadTs = "1700000000.000",
                        ts = "1700000001.000",
                        user = "U_SLOW_ORDER",
                        text = "<@USIDEKICK> first",
                    )
                )
            assertTrue(slowLookupEntered.await(5, TimeUnit.SECONDS))
            val ack2 =
                fixture.send(
                    messageJson(
                        channel = "C100",
                        threadTs = "1700000000.000",
                        ts = "1700000002.000",
                        user = "U_FAST_ORDER",
                        text = "second",
                    )
                )

            // Assert
            assertEquals(200, ack1.statusCode)
            assertEquals(200, ack2.statusCode)
            assertEquals(emptyList(), fixture.appendedMessageIds())
            assertFalse("U_FAST_ORDER" in fixture.slack.requestedUsers)

            allowSlowLookup.countDown()
            fixture.awaitQueuedEvents()
            assertEquals(listOf("1700000001.000", "1700000002.000"), fixture.appendedMessageIds())
        }
    }

    @Test
    fun `assistant messages and file shares share the global FIFO and preserve assistant context`() {
        // Arrange
        val slowLookupEntered = CountDownLatch(1)
        val allowSlowLookup = CountDownLatch(1)
        withFileServer { fileUrl ->
            Fixture(dir).use { fixture ->
                fixture.slack.threadReplies = { assistantContextReplies() }
                fixture.slack.userDetails = { userId ->
                    if (userId == "U_ASSIST_SLOW") {
                        slowLookupEntered.countDown()
                        assertTrue(allowSlowLookup.await(5, TimeUnit.SECONDS))
                    }
                    okUser(userId)
                }

                // Act
                val ack1 =
                    fixture.send(
                        assistantMessageJson(
                            "D200",
                            "1700000010.000",
                            "1700000011.000",
                            "U_ASSIST_SLOW",
                            "assistant first",
                        )
                    )
                assertTrue(slowLookupEntered.await(5, TimeUnit.SECONDS))
                val ack2 =
                    fixture.send(
                        fileShareJson(
                            "D200",
                            "im",
                            "1700000010.000",
                            "1700000012.000",
                            "U_ASSIST_FILE",
                            "assistant file",
                            "F1",
                            fileUrl,
                        )
                    )
                val ack3 =
                    fixture.send(
                        fileShareJson(
                            "C200",
                            "channel",
                            null,
                            "1700000013.000",
                            "U_CHANNEL_FILE",
                            "<@USIDEKICK> channel file",
                            "F2",
                            fileUrl,
                        )
                    )

                // Assert
                assertEquals(listOf(200, 200, 200), listOf(ack1, ack2, ack3).map { it.statusCode })
                assertEquals(emptyList(), fixture.appendedMessageIds())
                assertTrue(("D200" to "1700000010.000") in fixture.slack.requestedThreadReplies)

                allowSlowLookup.countDown()
                fixture.awaitQueuedEvents()
                val recorded = fixture.appendedMessages()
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
    }

    @Test
    fun `stop event returns prompt ACK and waits behind a blocked message lookup in the FIFO`() {
        // Arrange
        val slowLookupEntered = CountDownLatch(1)
        val allowSlowLookup = CountDownLatch(1)
        val agentStarted = CompletableDeferred<Unit>()
        val finishAgent = CompletableDeferred<Unit>()
        var stopRequested: () -> Boolean = { false }
        Fixture(
                dir = dir,
                agentExecutor =
                    AgentTurnExecutor { _, _, steer ->
                        stopRequested = steer::stopRequested
                        agentStarted.complete(Unit)
                        finishAgent.await()
                        if (steer.stopRequested()) {
                            TurnExecutionResult.Stopped(AgentStats("normal", AgentUsageStats()))
                        } else {
                            TurnExecutionResult.Completed(
                                AgentResponse("Finished"),
                                AgentStats("normal", AgentUsageStats()),
                            )
                        }
                    },
            )
            .use { fixture ->
                fixture.slack.userDetails = { userId ->
                    if (userId == "U_STOP_SLOW") {
                        slowLookupEntered.countDown()
                        assertTrue(allowSlowLookup.await(5, TimeUnit.SECONDS))
                    }
                    okUser(userId)
                }
                val ackInitial =
                    fixture.send(
                        assistantMessageJson(
                            "D300",
                            "1700000020.000",
                            "1700000020.001",
                            "U_STOP_INIT",
                            "long task",
                        )
                    )
                await(agentStarted)

                // Act
                val ackBlocked =
                    fixture.send(
                        assistantMessageJson(
                            "D300",
                            "1700000020.000",
                            "1700000021.000",
                            "U_STOP_SLOW",
                            "queued before stop",
                        )
                    )
                assertTrue(slowLookupEntered.await(5, TimeUnit.SECONDS))
                val ackStop =
                    fixture.send(
                        stopEventJson("D300", "1700000020.000", "1700000022.000", "U_STOP_SLOW")
                    )

                // Assert
                assertEquals(
                    listOf(200, 200, 200),
                    listOf(ackInitial, ackBlocked, ackStop).map { it.statusCode },
                )
                assertFalse(stopRequested())

                allowSlowLookup.countDown()
                fixture.awaitQueuedEvents()
                assertEquals(
                    listOf("1700000020.001", "1700000021.000"),
                    fixture.appendedMessageIds(),
                )
                assertTrue(stopRequested())
                finishAgent.complete(Unit)
                await(fixture.slack.replied)
                await(fixture.slack.cleared)
                assertEquals(
                    listOf("🫡 Stop received. Tools down."),
                    fixture.slack.replies.map { it.text },
                )
            }
    }

    @Test
    fun `agent execution stays independent of the Slack event FIFO`() {
        // Arrange
        val turn1Started = CompletableDeferred<Unit>()
        val turn2Started = CompletableDeferred<Unit>()
        val finishTurn1 = CompletableDeferred<Unit>()
        Fixture(
                dir = dir,
                agentExecutor =
                    AgentTurnExecutor { turn, _, _ ->
                        if (turn.context.conversation.conversationId.channelId == "C400") {
                            turn1Started.complete(Unit)
                            finishTurn1.await()
                        } else {
                            turn2Started.complete(Unit)
                        }
                        TurnExecutionResult.Completed(
                            AgentResponse("Finished"),
                            AgentStats("normal", AgentUsageStats()),
                        )
                    },
            )
            .use { fixture ->
                // Act
                val ack1 =
                    fixture.send(
                        appMentionJson(
                            channel = "C400",
                            threadTs = null,
                            ts = "1700000031.000",
                            user = "U_IND_1",
                            text = "<@USIDEKICK> first",
                        )
                    )
                await(turn1Started)
                val ack2 =
                    fixture.send(
                        appMentionJson(
                            channel = "C401",
                            threadTs = null,
                            ts = "1700000032.000",
                            user = "U_IND_2",
                            text = "<@USIDEKICK> second",
                        )
                    )

                // Assert
                assertEquals(200, ack1.statusCode)
                assertEquals(200, ack2.statusCode)
                await(turn2Started)
                finishTurn1.complete(Unit)
            }
    }

    @Test
    fun `failed standard event does not break following events in the FIFO`() {
        // Arrange
        Fixture(dir).use { fixture ->
            fixture.slack.userDetails = { userId ->
                if (userId == "U_FAIL_STD") throw IOException("users.info failed")
                okUser(userId)
            }

            // Act
            val ack1 =
                fixture.send(
                    appMentionJson(
                        channel = "C500",
                        threadTs = null,
                        ts = "1700000041.000",
                        user = "U_FAIL_STD",
                        text = "<@USIDEKICK> broken",
                    )
                )
            val ack2 =
                fixture.send(
                    appMentionJson(
                        channel = "C500",
                        threadTs = null,
                        ts = "1700000042.000",
                        user = "U_OK_STD",
                        text = "<@USIDEKICK> works",
                    )
                )
            fixture.awaitQueuedEvents()
            await(fixture.slack.replied)

            // Assert
            assertEquals(200, ack1.statusCode)
            assertEquals(200, ack2.statusCode)
            assertEquals(listOf("1700000042.000"), fixture.appendedMessageIds())
            assertEquals(listOf("Finished"), fixture.slack.replies.map { it.text })
        }
    }

    @Test
    fun `failed assistant event does not break following events in the FIFO`() {
        // Arrange
        Fixture(dir).use { fixture ->
            fixture.slack.userDetails = { userId ->
                if (userId == "U_FAIL_ASSIST") throw IOException("assistant lookup failed")
                okUser(userId)
            }

            // Act
            val ack1 =
                fixture.send(
                    assistantMessageJson(
                        channel = "D600",
                        threadTs = "1700000050.000",
                        ts = "1700000051.000",
                        user = "U_FAIL_ASSIST",
                        text = "broken",
                    )
                )
            val ack2 =
                fixture.send(
                    assistantMessageJson(
                        channel = "D600",
                        threadTs = "1700000050.000",
                        ts = "1700000052.000",
                        user = "U_OK_ASSIST",
                        text = "works",
                    )
                )
            fixture.awaitQueuedEvents()
            await(fixture.slack.replied)

            // Assert
            assertEquals(200, ack1.statusCode)
            assertEquals(200, ack2.statusCode)
            assertEquals(listOf("1700000052.000"), fixture.appendedMessageIds())
            assertEquals(listOf("Finished"), fixture.slack.replies.map { it.text })
        }
    }

    @Test
    fun `app home stays outside the live message FIFO`() {
        // Arrange
        val slowLookupEntered = CountDownLatch(1)
        val allowSlowLookup = CountDownLatch(1)
        Fixture(dir).use { fixture ->
            fixture.slack.userDetails = { userId ->
                if (userId == "U_HOME_SLOW") {
                    slowLookupEntered.countDown()
                    assertTrue(allowSlowLookup.await(5, TimeUnit.SECONDS))
                }
                okUser(userId)
            }

            try {
                // Act
                val ackMessage =
                    fixture.send(
                        appMentionJson(
                            channel = "C700",
                            threadTs = null,
                            ts = "1700000061.000",
                            user = "U_HOME_SLOW",
                            text = "<@USIDEKICK> hold fifo",
                        )
                    )
                assertTrue(slowLookupEntered.await(5, TimeUnit.SECONDS))
                val ackHome = fixture.send(appHomeOpenedJson(user = "U_VIEWER"))
                await(fixture.slack.viewPublished)

                // Assert
                assertEquals(200, ackMessage.statusCode)
                assertEquals(200, ackHome.statusCode)
                assertEquals(listOf("U_VIEWER"), fixture.slack.views.map { it.userId })
                assertEquals(emptyList(), fixture.appendedMessageIds())
            } finally {
                allowSlowLookup.countDown()
            }
        }
    }

    private class Fixture(
        dir: Path,
        agentExecutor: AgentTurnExecutor = AgentTurnExecutor { _, _, _ ->
            TurnExecutionResult.Completed(
                AgentResponse("Finished"),
                AgentStats("normal", AgentUsageStats()),
            )
        },
    ) : AutoCloseable {
        val slack =
            SlackActivityApi { 0L }
                .apply {
                    channelDetails = { channelId ->
                        ConversationsInfoResponse().apply {
                            isOk = true
                            channel =
                                Conversation().apply {
                                    id = channelId
                                    isIm = channelId.startsWith("D")
                                    name = if (isIm) null else "channel-$channelId"
                                }
                        }
                    }
                }
        private val scopeJob = SupervisorJob()
        private val scope = SidekickCoroutineScope(CoroutineScope(scopeJob))
        private val eventExecutor = SlackEventExecutor()
        private val config =
            AgentConfig("Sidekick", dir.resolve("state").toString(), dir.toString())
        private val paths = virtualPathsFactory(config, ChatPlatform.SLACK)
        private val sessions =
            SessionManager(
                FilesystemConversationStateStore(config, ChatPlatform.SLACK),
                paths,
                SessionContextCompactor { _, _, _ -> error("No compaction expected") },
                ProjectContexts(),
            )
        private val coordinator =
            TurnCoordinator(
                sessions,
                TurnParticipation(
                    config,
                    DeterministicParticipationClassifier(),
                    mock(LlmParticipationClassifier::class.java) {
                        error("No classification expected")
                    },
                ),
                agentExecutor,
                StubSkillsCatalog(),
            )
        private val recorded = RecordingIncomingMessagesRepository()
        private val queue = IncomingMessageQueue(scope, coordinator, recorded)
        private val receiveChatMessage =
            ReceiveChatMessageUsecase(
                queue,
                InMemoryChatSessions().chatSubscriptions,
                projectsService(),
                usersService(),
            )
        private val fileIngestor =
            SlackFileIngestor(
                "xoxb-test",
                paths,
                object : ImageSummarizer {
                    override suspend fun summarize(imagePath: Path): ImageSummarizer.Result =
                        error("No image summarization expected")
                },
            )
        private val appConfig =
            AppConfig.builder()
                .slack(
                    object : Slack() {
                        override fun methods() = slack.client

                        override fun methods(token: String?) = slack.client

                        override fun methods(token: String?, teamId: String?) = slack.client
                    }
                )
                .singleTeamBotToken("xoxb-test")
                .signingSecret(SIGNING_SECRET)
                .build()
        private val app =
            SlackAppFactory()
                .slackApp(
                    agentConfig = config,
                    slackAdapterConfig = appConfig,
                    sharedContext = SharedContext(),
                    slackBotProfile = SlackBotProfile(),
                    eventDeduper = HandledEventsDeduper(),
                    receiveChatMessage = receiveChatMessage,
                    slackFileIngestor = fileIngestor,
                    scope = scope,
                    incomingMessages = queue,
                    slackLookups = SlackApiClientImpl(),
                    renderer = ChatUiRenderer(),
                    eventExecutor = eventExecutor,
                )
        private val signatureGenerator = SlackSignature.Generator(SIGNING_SECRET)

        fun send(body: String): Response {
            val timestamp = Instant.now().epochSecond.toString()
            val signature = signatureGenerator.generate(timestamp, body)
            val headers =
                RequestHeaders(
                    mapOf(
                        SlackSignature.HeaderNames.X_SLACK_REQUEST_TIMESTAMP to listOf(timestamp),
                        SlackSignature.HeaderNames.X_SLACK_SIGNATURE to listOf(signature),
                    )
                )
            return app.run(EventRequest(body, headers))
        }

        fun awaitQueuedEvents() {
            eventExecutor.executorService.submit {}.get(5, TimeUnit.SECONDS)
        }

        fun appendedMessages(): List<IncomingMessage> = recorded.messages()

        fun appendedMessageIds(): List<String> = recorded.messages().map { it.id }

        override fun close() {
            eventExecutor.close()
            scope.close()
            runBlocking { withTimeout(5_000) { scopeJob.join() } }
            app.executorService().shutdownNow()
        }
    }

    private class RecordingIncomingMessagesRepository : IncomingMessagesRepository {
        private val delegate = InMemoryIncomingMessagesRepository()
        private val entries = mutableListOf<IncomingMessage>()

        @Synchronized fun messages(): List<IncomingMessage> = entries.toList()

        override suspend fun append(key: BatchKey, message: IncomingMessage) {
            synchronized(this) { entries += message }
            delegate.append(key, message)
        }

        override suspend fun drain(key: BatchKey): List<IncomingMessage> = delegate.drain(key)
    }

    companion object {
        private const val SIGNING_SECRET = "test-signing-secret"

        private fun okUser(userId: String) =
            UsersInfoResponse().apply {
                isOk = true
                user =
                    User().apply {
                        id = userId
                        realName = "User $userId"
                    }
            }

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

        private fun withFileServer(block: (String) -> Unit) {
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/file") { exchange ->
                val body = "hello".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            server.start()
            try {
                block("http://127.0.0.1:${server.address.port}/file")
            } finally {
                server.stop(0)
            }
        }

        private fun await(signal: CompletableDeferred<Unit>) = runBlocking {
            withTimeout(5_000) { signal.await() }
        }

        private fun eventEnvelope(eventJson: String): String =
            """{"type":"event_callback","team_id":"T123","event":$eventJson}"""

        private fun appMentionJson(
            channel: String,
            threadTs: String?,
            ts: String,
            user: String,
            text: String,
        ): String {
            val threadField = threadTs?.let { ""","thread_ts":"$it"""" }.orEmpty()
            return eventEnvelope(
                """{"type":"app_mention","channel":"$channel","ts":"$ts",""" +
                    """"user":"$user","text":"$text"$threadField}"""
            )
        }

        private fun messageJson(
            channel: String,
            threadTs: String?,
            ts: String,
            user: String,
            text: String,
        ): String {
            val threadField = threadTs?.let { ""","thread_ts":"$it"""" }.orEmpty()
            return eventEnvelope(
                """{"type":"message","channel":"$channel","channel_type":"channel",""" +
                    """"ts":"$ts","user":"$user","text":"$text"$threadField}"""
            )
        }

        private fun assistantMessageJson(
            channel: String,
            threadTs: String,
            ts: String,
            user: String,
            text: String,
        ): String =
            eventEnvelope(
                """{"type":"message","channel":"$channel","channel_type":"im",""" +
                    """"thread_ts":"$threadTs","ts":"$ts","user":"$user","text":"$text"}"""
            )

        private fun fileShareJson(
            channel: String,
            channelType: String,
            threadTs: String?,
            ts: String,
            user: String,
            text: String,
            fileId: String,
            downloadUrl: String,
        ): String {
            val threadField = threadTs?.let { ""","thread_ts":"$it"""" }.orEmpty()
            val fileJson =
                """{"id":"$fileId","name":"$fileId.txt","mimetype":"text/plain",""" +
                    """"filetype":"text","permalink":"https://slack.example/$fileId",""" +
                    """"url_private_download":"$downloadUrl"}"""
            return eventEnvelope(
                """{"type":"message","subtype":"file_share","channel":"$channel",""" +
                    """"channel_type":"$channelType","ts":"$ts","user":"$user",""" +
                    """"text":"$text"$threadField,"files":[$fileJson]}"""
            )
        }

        private fun stopEventJson(
            channel: String,
            threadTs: String,
            eventTs: String,
            user: String,
        ): String =
            eventEnvelope(
                """{"type":"agent_session_stopped","channel":"$channel",""" +
                    """"thread_ts":"$threadTs","event_ts":"$eventTs","user":"$user"}"""
            )

        private fun appHomeOpenedJson(user: String): String =
            eventEnvelope("""{"type":"app_home_opened","user":"$user","tab":"home"}""")
    }
}
