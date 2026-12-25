package com.github.uncomplexco.sidekick.usecases

import com.github.uncomplexco.sidekick.adapters.files.FilesystemConversationStateStore
import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.agent.AgentResponse
import com.github.uncomplexco.sidekick.application.agent.AgentTurnExecutor
import com.github.uncomplexco.sidekick.application.agent.TurnExecutionResult
import com.github.uncomplexco.sidekick.application.chat.ChannelVisibility
import com.github.uncomplexco.sidekick.application.chat.ChatChannelDetails
import com.github.uncomplexco.sidekick.application.chat.ChatConversationId
import com.github.uncomplexco.sidekick.application.chat.ChatConversationKind
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageQueue
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageType
import com.github.uncomplexco.sidekick.application.chat.PublishedMessage
import com.github.uncomplexco.sidekick.application.context.ProjectContexts
import com.github.uncomplexco.sidekick.application.context.SessionContextCompactor
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.conversation.SessionManager
import com.github.uncomplexco.sidekick.application.conversation.SessionMessage
import com.github.uncomplexco.sidekick.application.conversation.SessionMessageRole
import com.github.uncomplexco.sidekick.application.core.Project
import com.github.uncomplexco.sidekick.application.core.Projects
import com.github.uncomplexco.sidekick.application.core.SubscriptionSource
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.application.stats.AgentStats
import com.github.uncomplexco.sidekick.application.stats.AgentUsageStats
import com.github.uncomplexco.sidekick.application.turn.DeterministicParticipationClassifier
import com.github.uncomplexco.sidekick.application.turn.ResponseDelivery
import com.github.uncomplexco.sidekick.application.turn.ResponseMetadata
import com.github.uncomplexco.sidekick.application.turn.TurnCoordinator
import com.github.uncomplexco.sidekick.application.turn.TurnParticipation
import com.github.uncomplexco.sidekick.application.turn.TurnParticipationDecision
import com.github.uncomplexco.sidekick.application.turn.TurnParticipationReason
import com.github.uncomplexco.sidekick.ports.ParticipationClassifier
import com.github.uncomplexco.sidekick.testing.InMemoryChatSessions
import com.github.uncomplexco.sidekick.testing.InMemoryIncomingMessagesRepository
import com.github.uncomplexco.sidekick.testing.InMemoryProjectsRepository
import com.github.uncomplexco.sidekick.testing.StubChatAdapter
import com.github.uncomplexco.sidekick.testing.StubSkillsCatalog
import com.github.uncomplexco.sidekick.testing.usersService
import com.github.uncomplexco.sidekick.testing.virtualPathsFactory
import java.nio.file.Path
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class ReceiveChatMessageUsecaseTest {
    @TempDir lateinit var dir: Path

    @Test
    fun `live unsubscribe removes link immediately while earlier accepted work completes normally`() =
        runBlocking {
            // Arrange
            val turnStarted = CompletableDeferred<Unit>()
            val allowFinish = CompletableDeferred<Unit>()
            val seenBatches = mutableListOf<List<String>>()
            val turns =
                listOf(
                        AgentTurnExecutor { _, _, _, steer ->
                            turnStarted.complete(Unit)
                            allowFinish.await()
                            seenBatches += checkNotNull(steer.drain()).messages.map { it.id }
                            completed("Answer")
                        },
                        AgentTurnExecutor { turn, _, _, _ ->
                            seenBatches += turn.messages.map { it.id }
                            completed("Answer")
                        },
                    )
                    .iterator()
            val harness =
                Harness(dir) { turn, chat, chatTurn, steer ->
                    turns.next().execute(turn, chat, chatTurn, steer)
                }
            val thread = ChatConversationId("C123", "thread")
            val source = SubscriptionSource("slack:Thread", "C123:thread")
            val chat = StubChatAdapter()
            val unsubChat = StubChatAdapter()

            // Act
            withTimeout(10_000) {
                val first =
                    harness.usecase.execute(
                        ReceiveChatMessageUsecase.Command(
                            thread,
                            message("m1", "<@UBOT> start", IncomingMessageType.EXPLICIT_MENTION),
                            chat,
                        )
                    )
                turnStarted.await()
                val steered =
                    harness.usecase.execute(
                        ReceiveChatMessageUsecase.Command(
                            thread,
                            message("m2", "follow up", IncomingMessageType.PASSIVE_MESSAGE),
                            chat,
                        )
                    )
                val unsubResult =
                    harness.usecase.execute(
                        ReceiveChatMessageUsecase.Command(
                            thread,
                            message(
                                "m3",
                                "<@UBOT> unsubscribe",
                                IncomingMessageType.EXPLICIT_MENTION,
                            ),
                            unsubChat,
                        )
                    )
                val subscribedAfterUnsub =
                    harness.chatSessions.subscriptions.findSessionUids(source)
                val ignoredAfterUnsub =
                    harness.usecase.execute(
                        ReceiveChatMessageUsecase.Command(
                            thread,
                            message(
                                "m4",
                                "passive after unsub",
                                IncomingMessageType.PASSIVE_MESSAGE,
                            ),
                            chat,
                        )
                    )
                allowFinish.complete(Unit)
                harness.joinTurns()
                val resumed =
                    harness.usecase.execute(
                        ReceiveChatMessageUsecase.Command(
                            thread,
                            message("m5", "<@UBOT> resume", IncomingMessageType.EXPLICIT_MENTION),
                            chat,
                        )
                    )
                harness.joinTurns()

                // Assert
                assertEquals(
                    ReceiveChatMessageUsecase.Result.Enqueued(ConversationId("C123", "thread")),
                    first,
                )
                assertEquals(
                    ReceiveChatMessageUsecase.Result.Enqueued(ConversationId("C123", "thread")),
                    steered,
                )
                assertEquals(ReceiveChatMessageUsecase.Result.Unsubscribed, unsubResult)
                assertEquals(emptySet(), subscribedAfterUnsub)
                assertEquals(listOf("Unsubscribed. Mention me to resume"), unsubChat.replies)
                assertEquals(emptyList(), unsubChat.lifecycleEvents)
                assertEquals(emptyList(), unsubChat.requestedUsers)
                assertEquals(ReceiveChatMessageUsecase.Result.Ignored, ignoredAfterUnsub)
                assertEquals(
                    ReceiveChatMessageUsecase.Result.Enqueued(ConversationId("C123", "thread")),
                    resumed,
                )
                assertEquals(
                    setOf("C123:thread"),
                    harness.chatSessions.subscriptions.findSessionUids(source),
                )
                assertEquals(listOf(listOf("m1", "m2"), listOf("m5")), seenBatches)
                assertEquals(
                    listOf("m1", "m2", "m5"),
                    harness.store
                        .load(ConversationId("C123", "thread"))
                        .messages
                        .filter { it.role == SessionMessageRole.USER }
                        .map { it.id },
                )
            }
        }

    @Test
    fun `explicit mention unsubscribe acknowledges without link and avoids project user or history writes`() =
        runBlocking {
            // Arrange
            val harness = Harness(dir) { _, _, _, _ -> error("Agent must not run") }
            val chat = StubChatAdapter()

            // Act
            val result =
                harness.usecase.execute(
                    ReceiveChatMessageUsecase.Command(
                        ChatConversationId("C123"),
                        message("m1", "<@UBOT> unsubscribe", IncomingMessageType.EXPLICIT_MENTION),
                        chat,
                    )
                )
            harness.joinTurns()

            // Assert
            assertEquals(ReceiveChatMessageUsecase.Result.Unsubscribed, result)
            assertEquals(listOf("Unsubscribed. Mention me to resume"), chat.replies)
            assertEquals(emptyList(), chat.lifecycleEvents)
            assertEquals(emptyList(), chat.requestedProjects)
            assertEquals(emptyList(), chat.requestedUsers)
            assertEquals(null, harness.projectsRepo.findByUid("C123"))
            assertFalse(harness.store.exists(ConversationId("C123", "m1")))
        }

    @ParameterizedTest(name = "passive subscribed text stays ordinary: {0}")
    @ValueSource(strings = ["unsubscribe", "don't reply", "<@UBOT> unsubscribe"])
    fun `passive subscribed message with unsubscribe text follows normal flow without unsubscribing`(
        text: String
    ) = runBlocking {
        // Arrange
        val harness = Harness(dir)
        val thread = ChatConversationId("C123", "thread")
        val conversation = ConversationId("C123", "thread")
        val source = SubscriptionSource("slack:Thread", "C123:thread")
        harness.chatSessions.sessions.insert(conversation.lockKey(), 1L, Instant.EPOCH)
        harness.chatSessions.subscriptions.subscribe(conversation.lockKey(), source)
        harness.store.save(
            conversation,
            harness.store.load(conversation).also {
                it.messages +=
                    SessionMessage(
                        "prev",
                        SessionMessageRole.ASSISTANT,
                        text = "Prior reply",
                        createdAtMs = 0,
                    )
            },
        )
        val chat = StubChatAdapter()

        // Act
        val result =
            harness.usecase.execute(
                ReceiveChatMessageUsecase.Command(
                    thread,
                    message("m1", text, IncomingMessageType.PASSIVE_MESSAGE),
                    chat,
                )
            )
        harness.joinTurns()

        // Assert
        assertEquals(ReceiveChatMessageUsecase.Result.Enqueued(conversation), result)
        assertEquals(
            setOf(conversation.lockKey()),
            harness.chatSessions.subscriptions.findSessionUids(source),
        )
        assertEquals(listOf("Answer"), chat.replies)
    }

    @Test
    fun `passive unsubscribe text during active turn steers normally and stays subscribed`() =
        runBlocking {
            // Arrange
            val turnStarted = CompletableDeferred<Unit>()
            val allowDrain = CompletableDeferred<Unit>()
            val seenIds = mutableListOf<List<String>>()
            val turns =
                listOf(
                        AgentTurnExecutor { _, _, _, steer ->
                            turnStarted.complete(Unit)
                            allowDrain.await()
                            seenIds += checkNotNull(steer.drain()).messages.map { it.id }
                            completed("Answer")
                        },
                        AgentTurnExecutor { turn, _, _, _ ->
                            seenIds += turn.messages.map { it.id }
                            completed("Answer")
                        },
                    )
                    .iterator()
            val harness =
                Harness(dir) { turn, chat, chatTurn, steer ->
                    turns.next().execute(turn, chat, chatTurn, steer)
                }
            val thread = ChatConversationId("C123", "thread")
            val source = SubscriptionSource("slack:Thread", "C123:thread")
            val chat = StubChatAdapter()

            // Act
            withTimeout(10_000) {
                harness.usecase.execute(
                    ReceiveChatMessageUsecase.Command(
                        thread,
                        message("m1", "<@UBOT> start", IncomingMessageType.EXPLICIT_MENTION),
                        chat,
                    )
                )
                turnStarted.await()
                val passiveCommand =
                    harness.usecase.execute(
                        ReceiveChatMessageUsecase.Command(
                            thread,
                            message(
                                "m2",
                                "don't reply to that email",
                                IncomingMessageType.PASSIVE_MESSAGE,
                            ),
                            chat,
                        )
                    )
                allowDrain.complete(Unit)
                harness.joinTurns()
                val followUp =
                    harness.usecase.execute(
                        ReceiveChatMessageUsecase.Command(
                            thread,
                            message("m3", "still listening?", IncomingMessageType.PASSIVE_MESSAGE),
                            chat,
                        )
                    )
                harness.joinTurns()

                // Assert
                assertEquals(
                    ReceiveChatMessageUsecase.Result.Enqueued(ConversationId("C123", "thread")),
                    passiveCommand,
                )
                assertEquals(
                    ReceiveChatMessageUsecase.Result.Enqueued(ConversationId("C123", "thread")),
                    followUp,
                )
                assertEquals(
                    setOf("C123:thread"),
                    harness.chatSessions.subscriptions.findSessionUids(source),
                )
                assertEquals(listOf(listOf("m1", "m2"), listOf("m3")), seenIds)
                assertEquals(listOf("Answer", "Answer"), chat.replies)
            }
        }

    @Test
    fun `assistant DM message with unsubscribe text follows normal flow without unsubscribing`() =
        runBlocking {
            // Arrange
            val harness = Harness(dir)
            val dm = ChatConversationId("D123")
            val source = SubscriptionSource("slack:Thread", "D123:m1")
            val chat =
                StubChatAdapter(
                    channels = mapOf("D123" to ChatChannelDetails(ChannelVisibility.DIRECT_MESSAGE))
                )

            // Act
            val result =
                harness.usecase.execute(
                    ReceiveChatMessageUsecase.Command(
                        dm,
                        message(
                            "m1",
                            "stop replying to customers",
                            IncomingMessageType.ASSISTANT_MESSAGE,
                        ),
                        chat,
                    )
                )
            harness.joinTurns()

            // Assert
            assertEquals(
                ReceiveChatMessageUsecase.Result.Enqueued(ConversationId("D123", "m1")),
                result,
            )
            assertEquals(
                setOf("D123:m1"),
                harness.chatSessions.subscriptions.findSessionUids(source),
            )
            assertEquals(listOf("Answer"), chat.replies)
        }

    @Test
    fun `assistant DM root and thread replies are persisted across steering and the next turn`() =
        runBlocking {
            // Arrange
            val started = CompletableDeferred<Unit>()
            val allowDrain = CompletableDeferred<Unit>()
            val drained = CompletableDeferred<Unit>()
            val finishFirst = CompletableDeferred<Unit>()
            val secondStarted = CompletableDeferred<Unit>()
            val finishSecond = CompletableDeferred<Unit>()
            val turns =
                listOf(
                        AgentTurnExecutor { _, _, _, steering ->
                            started.complete(Unit)
                            allowDrain.await()
                            steering.drain()
                            drained.complete(Unit)
                            finishFirst.await()
                            completed("First answer")
                        },
                        AgentTurnExecutor { _, _, _, _ ->
                            secondStarted.complete(Unit)
                            finishSecond.await()
                            completed("Next answer")
                        },
                    )
                    .iterator()
            val harness =
                Harness(dir) { turn, chat, chatTurn, steer ->
                    turns.next().execute(turn, chat, chatTurn, steer)
                }
            val dm = ChatConversationId("D123")
            val thread = ChatConversationId("D123", "m1")
            val session = ConversationId("D123", "m1")
            val firstChat =
                StubChatAdapter(
                    channels = mapOf("D123" to ChatChannelDetails(ChannelVisibility.DIRECT_MESSAGE))
                )
            val clarificationChat = StubChatAdapter()
            val nextChat = StubChatAdapter()
            val detailsChat = StubChatAdapter()

            suspend fun receive(
                chatId: ChatConversationId,
                id: String,
                text: String,
                chat: ChatPlatformAdapter,
            ) =
                harness.usecase.execute(
                    ReceiveChatMessageUsecase.Command(
                        chatId,
                        message(id, text, IncomingMessageType.ASSISTANT_MESSAGE),
                        chat,
                    )
                )

            fun committedUserReplies() =
                harness.store
                    .load(session)
                    .messages
                    .filter { it.role == SessionMessageRole.USER }
                    .associate { it.id to it.replied }

            withTimeout(10_000) {
                val initial = receive(dm, "m1", "Start the work", firstChat)
                started.await()

                // Act
                val clarification = receive(thread, "m2", "One clarification", clarificationChat)
                val later: ReceiveChatMessageUsecase.Result
                val details: ReceiveChatMessageUsecase.Result
                val beforeSecondAnswer: Map<String, Boolean?>
                try {
                    allowDrain.complete(Unit)
                    drained.await()
                    later = receive(thread, "m3", "Next request", nextChat)
                    details = receive(thread, "m4", "More details", detailsChat)
                    finishFirst.complete(Unit)
                    secondStarted.await()
                    beforeSecondAnswer = committedUserReplies()
                } finally {
                    allowDrain.complete(Unit)
                    finishFirst.complete(Unit)
                    finishSecond.complete(Unit)
                }
                harness.joinTurns()

                // Assert
                val enqueued = ReceiveChatMessageUsecase.Result.Enqueued(session)
                assertEquals(
                    listOf(enqueued, enqueued, enqueued, enqueued),
                    listOf(initial, clarification, later, details),
                )
                assertEquals(
                    mapOf("m1" to true, "m2" to true, "m3" to null, "m4" to null),
                    beforeSecondAnswer,
                )
                assertEquals(
                    mapOf("m1" to true, "m2" to true, "m3" to true, "m4" to true),
                    committedUserReplies(),
                )
                assertEquals(listOf("First answer"), firstChat.replies)
                assertEquals(emptyList(), clarificationChat.replies)
                assertEquals(listOf("Next answer"), nextChat.replies)
                assertEquals(emptyList(), detailsChat.replies)
            }
        }

    @Test
    fun `explicit non-leading mention with unsubscribe text removes link and acknowledges`() =
        runBlocking {
            // Arrange
            val harness = Harness(dir) { _, _, _, _ -> error("Agent must not run") }
            val thread = ChatConversationId("C123", "thread")
            val source = SubscriptionSource("slack:Thread", "C123:thread")
            harness.chatSessions.sessions.insert("C123:thread", 1L, Instant.EPOCH)
            harness.chatSessions.subscriptions.subscribe("C123:thread", source)
            val chat = StubChatAdapter()

            // Act
            val result =
                harness.usecase.execute(
                    ReceiveChatMessageUsecase.Command(
                        thread,
                        message(
                            "m1",
                            "hey please <@UBOT> unsubscribe from here",
                            IncomingMessageType.EXPLICIT_MENTION,
                        ),
                        chat,
                    )
                )
            harness.joinTurns()

            // Assert
            assertEquals(ReceiveChatMessageUsecase.Result.Unsubscribed, result)
            assertEquals(emptySet(), harness.chatSessions.subscriptions.findSessionUids(source))
            assertEquals(listOf("Unsubscribed. Mention me to resume"), chat.replies)
        }

    @Test
    fun `passive channel root is ignored silently`() = runBlocking {
        val harness = Harness(dir) { _, _, _, _ -> error("Agent must not run") }
        val chat = StubChatAdapter()

        val result =
            harness.usecase.execute(
                ReceiveChatMessageUsecase.Command(
                    ChatConversationId("C123"),
                    message("m1", "chatter", IncomingMessageType.PASSIVE_MESSAGE),
                    chat,
                )
            )
        harness.joinTurns()

        assertEquals(ReceiveChatMessageUsecase.Result.Ignored, result)
        assertEquals(emptyList(), chat.replies)
        assertEquals(emptyList(), chat.lifecycleEvents)
        assertEquals(emptyList(), chat.requestedProjects)
        assertEquals(emptyList(), chat.requestedUsers)
    }

    @Test
    fun `unsubscribed passive unsubscribe command is ignored silently`() = runBlocking {
        // Arrange
        val harness = Harness(dir) { _, _, _, _ -> error("Agent must not run") }
        val chat = StubChatAdapter()

        // Act
        val result =
            harness.usecase.execute(
                ReceiveChatMessageUsecase.Command(
                    ChatConversationId("C123", "thread"),
                    message("m1", "unsubscribe", IncomingMessageType.PASSIVE_MESSAGE),
                    chat,
                )
            )
        harness.joinTurns()

        // Assert
        assertEquals(ReceiveChatMessageUsecase.Result.Ignored, result)
        assertEquals(emptyList(), chat.replies)
        assertEquals(emptyList(), chat.lifecycleEvents)
        assertEquals(emptyList(), chat.requestedProjects)
        assertEquals(emptyList(), chat.requestedUsers)
    }

    @ParameterizedTest(name = "unsubscribe phrase: {0}")
    @ValueSource(
        strings =
            [
                "unsubscribe",
                "stop replying",
                "stop responding",
                "stop participating",
                "stop watching",
                "mute this thread",
                "leave this thread",
                "don't reply",
                "don't participate",
                "don't watch",
            ]
    )
    fun `preserves existing unsubscribe regex patterns on subscribed threads`(phrase: String) =
        runBlocking {
            // Arrange
            val harness = Harness(dir)
            val thread = ChatConversationId("C123", "thread")
            val source = SubscriptionSource("slack:Thread", "C123:thread")
            harness.chatSessions.sessions.insert("C123:thread", 1L, Instant.EPOCH)
            harness.chatSessions.subscriptions.subscribe("C123:thread", source)
            val chat = StubChatAdapter()

            // Act
            val result =
                harness.usecase.execute(
                    ReceiveChatMessageUsecase.Command(
                        thread,
                        message("m1", "<@UBOT> $phrase", IncomingMessageType.EXPLICIT_MENTION),
                        chat,
                    )
                )
            harness.joinTurns()

            // Assert
            assertEquals(ReceiveChatMessageUsecase.Result.Unsubscribed, result)
            assertEquals(emptySet(), harness.chatSessions.subscriptions.findSessionUids(source))
            assertEquals(listOf("Unsubscribed. Mention me to resume"), chat.replies)
        }

    @Test
    fun `passive Discord message retains the source channel when the subscription points to a different session channel`() =
        runBlocking {
            // Arrange
            val seenChannels = mutableListOf<Pair<ConversationId, String?>>()
            val harness =
                Harness(dir, platform = ChatPlatform.DISCORD) { turn, _, _, _ ->
                    seenChannels +=
                        turn.context.conversation.conversationId to turn.context.chatChannelId
                    completed("Answer")
                }
            harness.projectsRepo.addIfAbsent(
                Project(
                    "original-channel",
                    ChatPlatform.DISCORD,
                    "Existing",
                    "original-channel",
                    Instant.EPOCH,
                )
            )
            val expected = ConversationId("original-channel", "original-thread")
            harness.chatSessions.sessions.insert(expected.lockKey(), 1L, Instant.EPOCH)
            harness.chatSessions.subscriptions.subscribe(
                expected.lockKey(),
                SubscriptionSource("discord:Thread", "thread"),
            )
            harness.store.save(
                expected,
                harness.store.load(expected).also {
                    it.messages +=
                        SessionMessage(
                            "prev",
                            SessionMessageRole.ASSISTANT,
                            text = "Prior reply",
                            createdAtMs = 0,
                        )
                },
            )
            val chat = StubChatAdapter(channelLookup = { error("Existing project was looked up") })

            // Act
            val result =
                harness.usecase.execute(
                    ReceiveChatMessageUsecase.Command(
                        ChatConversationId("channel", "thread", ChatPlatform.DISCORD),
                        message("m1", "follow up", IncomingMessageType.PASSIVE_MESSAGE),
                        chat,
                    )
                )
            harness.joinTurns()

            // Assert
            assertEquals(ReceiveChatMessageUsecase.Result.Enqueued(expected), result)
            val (session, channel) = seenChannels.single()
            assertEquals(expected, session)
            assertEquals("channel", channel)
            assertEquals(listOf("Answer"), chat.replies)
            assertTrue(chat.historyRequests.isEmpty())
        }

    @Test
    fun `preserves initial seedHistory rule from raw chat conversation and message type`() =
        runBlocking {
            // Arrange
            val harness = Harness(dir)
            val rootChat = StubChatAdapter()
            val threadChat = StubChatAdapter()
            val dmChat =
                StubChatAdapter(
                    channels = mapOf("D123" to ChatChannelDetails(ChannelVisibility.DIRECT_MESSAGE))
                )
            val passiveChat = StubChatAdapter()
            harness.chatSessions.sessions.insert("C123:passive-thread", 1L, Instant.EPOCH)
            harness.chatSessions.subscriptions.subscribe(
                "C123:passive-thread",
                SubscriptionSource("slack:Thread", "C123:passive-thread"),
            )

            // Act
            harness.usecase.execute(
                ReceiveChatMessageUsecase.Command(
                    ChatConversationId("C123"),
                    message("root", "<@UBOT> hi", IncomingMessageType.EXPLICIT_MENTION),
                    rootChat,
                )
            )
            harness.usecase.execute(
                ReceiveChatMessageUsecase.Command(
                    ChatConversationId("C123", "t1"),
                    message("m1", "<@UBOT> hi", IncomingMessageType.EXPLICIT_MENTION),
                    threadChat,
                )
            )
            harness.usecase.execute(
                ReceiveChatMessageUsecase.Command(
                    ChatConversationId("D123", kind = ChatConversationKind.DIRECT_MESSAGE),
                    message("dm1", "hi", IncomingMessageType.ASSISTANT_MESSAGE),
                    dmChat,
                )
            )
            harness.usecase.execute(
                ReceiveChatMessageUsecase.Command(
                    ChatConversationId("C123", "passive-thread"),
                    message("p1", "hi", IncomingMessageType.PASSIVE_MESSAGE),
                    passiveChat,
                )
            )
            harness.joinTurns()

            // Assert
            assertEquals(emptyList(), rootChat.historyRequests)
            assertEquals(listOf(ConversationId("C123", "t1")), threadChat.historyRequests)
            assertEquals(listOf(ConversationId("D123", "dm1")), dmChat.historyRequests)
            assertEquals(emptyList(), passiveChat.historyRequests)
        }

    @Test
    fun `cooperative stop keeps the thread subscribed for later passive messages`() = runBlocking {
        // Arrange
        val turnStarted = CompletableDeferred<Unit>()
        val finishStopped = CompletableDeferred<Unit>()
        val harness =
            Harness(dir) { turn, _, _, steer ->
                if (turn.messages.first().id == "m1") {
                    turnStarted.complete(Unit)
                    finishStopped.await()
                    if (steer.stopRequested()) {
                        TurnExecutionResult.Stopped(AgentStats("normal", AgentUsageStats()))
                    } else {
                        completed("Unexpected")
                    }
                } else {
                    completed("After stop")
                }
            }
        val thread = ChatConversationId("C123", "thread")
        val source = SubscriptionSource("slack:Thread", "C123:thread")
        val chat = StubChatAdapter()

        // Act
        withTimeout(10_000) {
            harness.usecase.execute(
                ReceiveChatMessageUsecase.Command(
                    thread,
                    message("m1", "<@UBOT> start", IncomingMessageType.EXPLICIT_MENTION),
                    chat,
                )
            )
            turnStarted.await()
            harness.queue.requestStop(thread)
            finishStopped.complete(Unit)
            harness.joinTurns()
            val afterStop =
                harness.usecase.execute(
                    ReceiveChatMessageUsecase.Command(
                        thread,
                        message("m2", "follow up after stop", IncomingMessageType.PASSIVE_MESSAGE),
                        chat,
                    )
                )
            harness.joinTurns()

            // Assert
            assertEquals(
                ReceiveChatMessageUsecase.Result.Enqueued(ConversationId("C123", "thread")),
                afterStop,
            )
            assertEquals(
                setOf("C123:thread"),
                harness.chatSessions.subscriptions.findSessionUids(source),
            )
            assertEquals(listOf("🫡 Stop received. Tools down.", "After stop"), chat.replies)
        }
    }

    @Test
    fun `message arriving during active stop returns Ignored instead of Enqueued`() = runBlocking {
        // Arrange
        val turnStarted = CompletableDeferred<Unit>()
        val finishStopped = CompletableDeferred<Unit>()
        val harness =
            Harness(dir) { _, _, _, steer ->
                turnStarted.complete(Unit)
                finishStopped.await()
                check(steer.stopRequested())
                TurnExecutionResult.Stopped(AgentStats("normal", AgentUsageStats()))
            }
        val thread = ChatConversationId("C123", "thread")
        val chat = StubChatAdapter()

        // Act
        withTimeout(10_000) {
            harness.usecase.execute(
                ReceiveChatMessageUsecase.Command(
                    thread,
                    message("m1", "<@UBOT> start", IncomingMessageType.EXPLICIT_MENTION),
                    chat,
                )
            )
            turnStarted.await()
            harness.queue.requestStop(thread)
            val duringStop =
                harness.usecase.execute(
                    ReceiveChatMessageUsecase.Command(
                        thread,
                        message("m2", "ignored during stop", IncomingMessageType.PASSIVE_MESSAGE),
                        chat,
                    )
                )
            finishStopped.complete(Unit)
            harness.joinTurns()

            // Assert
            assertEquals(ReceiveChatMessageUsecase.Result.Ignored, duringStop)
            assertEquals(listOf("🫡 Stop received. Tools down."), chat.replies)
        }
    }

    @Test
    fun `unsubscribe removes link and completes when ack delivery fails`() = runBlocking {
        // Arrange
        val harness = Harness(dir)
        val thread = ChatConversationId("C123", "thread")
        val source = SubscriptionSource("slack:Thread", "C123:thread")
        harness.chatSessions.sessions.insert("C123:thread", 1L, Instant.EPOCH)
        harness.chatSessions.subscriptions.subscribe("C123:thread", source)
        val base = StubChatAdapter()
        val attemptedReplies = mutableListOf<String>()
        val failingAckChat =
            object : ChatPlatformAdapter by base {
                override val turn =
                    base.turn.copy(
                        delivery =
                            object : ResponseDelivery {
                                override suspend fun deliver(
                                    response: AgentResponse,
                                    metadata: ResponseMetadata,
                                ): PublishedMessage {
                                    attemptedReplies += response.text
                                    error("Slack unreachable")
                                }
                            }
                    )
            }

        // Act
        val result =
            harness.usecase.execute(
                ReceiveChatMessageUsecase.Command(
                    thread,
                    message("m1", "<@UBOT> unsubscribe", IncomingMessageType.EXPLICIT_MENTION),
                    failingAckChat,
                )
            )

        // Assert
        assertEquals(ReceiveChatMessageUsecase.Result.Unsubscribed, result)
        assertEquals(emptySet(), harness.chatSessions.subscriptions.findSessionUids(source))
        assertEquals(listOf("Unsubscribed. Mention me to resume"), attemptedReplies)
    }

    @Test
    fun `unsubscribe propagates cancellation during ack delivery`() = runBlocking {
        // Arrange
        val harness = Harness(dir)
        val thread = ChatConversationId("C123", "thread")
        val source = SubscriptionSource("slack:Thread", "C123:thread")
        harness.chatSessions.sessions.insert("C123:thread", 1L, Instant.EPOCH)
        harness.chatSessions.subscriptions.subscribe("C123:thread", source)
        val base = StubChatAdapter()
        val cancellingAckChat =
            object : ChatPlatformAdapter by base {
                override val turn =
                    base.turn.copy(
                        delivery =
                            object : ResponseDelivery {
                                override suspend fun deliver(
                                    response: AgentResponse,
                                    metadata: ResponseMetadata,
                                ): PublishedMessage = throw CancellationException("cancelled ack")
                            }
                    )
            }

        // Act / Assert
        assertFailsWith<CancellationException> {
            harness.usecase.execute(
                ReceiveChatMessageUsecase.Command(
                    thread,
                    message("m1", "<@UBOT> unsubscribe", IncomingMessageType.EXPLICIT_MENTION),
                    cancellingAckChat,
                )
            )
        }
        assertEquals(emptySet(), harness.chatSessions.subscriptions.findSessionUids(source))
    }

    private class Harness(
        dir: Path,
        platform: ChatPlatform = ChatPlatform.SLACK,
        agent: AgentTurnExecutor = AgentTurnExecutor { _, _, _, _ -> completed("Answer") },
    ) {
        private val config =
            AgentConfig("Sidekick", dir.resolve("state").toString(), dir.toString()).also {
                it.botUsername = "UBOT"
            }
        val store = FilesystemConversationStateStore(config, platform)
        val chatSessions = InMemoryChatSessions()
        val projectsRepo = InMemoryProjectsRepository()
        private val sessions =
            SessionManager(
                store,
                virtualPathsFactory(config, platform),
                SessionContextCompactor { _, _, _ -> error("Unexpected compaction") },
                ProjectContexts(),
            )
        private val coordinator =
            TurnCoordinator(
                sessions,
                TurnParticipation(
                    config,
                    DeterministicParticipationClassifier(),
                    ParticipationClassifier {
                        TurnParticipationDecision.Respond(TurnParticipationReason.CLASSIFIER)
                    },
                ),
                agent,
                StubSkillsCatalog(),
            )
        private val scopeJob = SupervisorJob()
        val queue =
            IncomingMessageQueue(
                SidekickCoroutineScope(CoroutineScope(scopeJob)),
                coordinator,
                InMemoryIncomingMessagesRepository(),
            )
        val usecase =
            ReceiveChatMessageUsecase(
                queue,
                chatSessions.chatSubscriptions,
                Projects(projectsRepo, platform),
                usersService(),
            )

        suspend fun joinTurns() {
            withTimeout(10_000) { scopeJob.children.toList().forEach { it.join() } }
        }
    }

    companion object {
        private fun message(
            id: String,
            text: String,
            type: IncomingMessageType,
        ) = IncomingMessage(id, 1, MessageAuthor("U123", "Ada"), text, type)

        private fun completed(text: String) =
            TurnExecutionResult.Completed(
                AgentResponse(text),
                AgentStats("normal", AgentUsageStats()),
            )
    }
}
