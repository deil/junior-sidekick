package com.github.uncomplexco.sidekick.application.turn

import com.github.uncomplexco.sidekick.adapters.files.FilesystemConversationStateStore
import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.agent.AgentResponse
import com.github.uncomplexco.sidekick.application.agent.AgentTurnExecutor
import com.github.uncomplexco.sidekick.application.agent.TurnExecutionResult
import com.github.uncomplexco.sidekick.application.agent.skills.Skill
import com.github.uncomplexco.sidekick.application.agent.skills.SkillCatalog
import com.github.uncomplexco.sidekick.application.chat.ChannelVisibility
import com.github.uncomplexco.sidekick.application.chat.ChatChannelDetails
import com.github.uncomplexco.sidekick.application.chat.ChatConversationId
import com.github.uncomplexco.sidekick.application.chat.ChatDestination
import com.github.uncomplexco.sidekick.application.chat.ChatMessage
import com.github.uncomplexco.sidekick.application.chat.ChatMessageEvent
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.chat.ChatSourceScope
import com.github.uncomplexco.sidekick.application.chat.ChatTurn
import com.github.uncomplexco.sidekick.application.chat.Inbox
import com.github.uncomplexco.sidekick.application.chat.IncomingChatFile
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageQueue
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageType
import com.github.uncomplexco.sidekick.application.chat.PublishedMessage
import com.github.uncomplexco.sidekick.application.chat.SteeringInbox
import com.github.uncomplexco.sidekick.application.chat.SteeringInput
import com.github.uncomplexco.sidekick.application.chat.TurnLifecycle
import com.github.uncomplexco.sidekick.application.context.ProjectContext
import com.github.uncomplexco.sidekick.application.context.ProjectContexts
import com.github.uncomplexco.sidekick.application.context.SessionContextCompactor
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.conversation.SessionManager
import com.github.uncomplexco.sidekick.application.conversation.SessionMessage
import com.github.uncomplexco.sidekick.application.conversation.SessionMessageRole
import com.github.uncomplexco.sidekick.application.core.Project
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.application.stats.AgentStats
import com.github.uncomplexco.sidekick.application.stats.AgentUsageStats
import com.github.uncomplexco.sidekick.application.stats.TurnStats
import com.github.uncomplexco.sidekick.testing.InMemoryInboxRepository
import com.github.uncomplexco.sidekick.testing.InMemoryIncomingMessagesRepository
import com.github.uncomplexco.sidekick.testing.InMemoryProjectsRepository
import com.github.uncomplexco.sidekick.testing.InMemorySessionsRepository
import com.github.uncomplexco.sidekick.testing.StubChatAdapter
import com.github.uncomplexco.sidekick.testing.StubSkillsCatalog
import com.github.uncomplexco.sidekick.testing.incomingMessageQueue
import com.github.uncomplexco.sidekick.testing.testAutomation
import com.github.uncomplexco.sidekick.testing.virtualPathsFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoInteractions

class TurnCoordinatorTest {
    private fun testQueue(
        scope: SidekickCoroutineScope,
        coordinator: TurnCoordinator,
        chat: ChatPlatformAdapter,
    ) = incomingMessageQueue(scope, coordinator, InMemoryIncomingMessagesRepository(), chat)

    private suspend fun IncomingMessageQueue.enqueue(
        chatId: ChatConversationId,
        session: ConversationId,
        message: IncomingMessage,
    ) =
        enqueue(
            chatId,
            session,
            message,
            chatId.platform,
        )

    private fun events(id: ChatConversationId, messages: List<IncomingMessage>) = messages.map {
        ChatMessageEvent(id.channelId, id.threadId, it)
    }

    @TempDir lateinit var dir: Path

    @Nested
    inner class ProjectConfiguration {
        @ParameterizedTest
        @ValueSource(
            strings = ["---\ntags: [engineering", "---\ntags: engineering\n---\nInstructions"]
        )
        fun `invalid project configuration reports failure before preparation or recording`(
            markdown: String
        ) = runBlocking {
            // Arrange
            val config = config()
            val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
            val sessions = conversationManager(config, store)
            val conversation = ConversationId("C123", "thread")
            sessions.recordIncomingMessages(
                conversation,
                false,
                { emptyList() },
                listOf(
                    SessionMessage(
                        "old",
                        SessionMessageRole.USER,
                        MessageAuthor("U123", "User"),
                        "Earlier request",
                        createdAtMs = 0,
                    )
                ),
                emptyList(),
                sessions.resolveProjectContext(conversation),
            )
            val paths =
                virtualPathsFactory(config, ChatPlatform.SLACK).forConversation(conversation)
            Files.writeString(paths.projectRoot.resolve("AGENTS.md"), markdown)
            val replies = mutableListOf<String>()
            val lifecycle = mutableListOf<String>()
            val ingested = mutableListOf<List<IncomingChatFile>>()
            val executed = mutableListOf<RecordedTurn>()
            val coordinator =
                TurnCoordinator(
                    sessions,
                    participation(config),
                    AgentTurnExecutor { turn, _, _, _ ->
                        executed += turn
                        successfulResult()
                    },
                    StubSkillsCatalog(),
                )
            val chat = chat(replies, lifecycle, ingestedFiles = ingested)

            // Act
            coordinator.runIncoming(ChatConversationId("C123", "thread"), incoming(1), chat)

            // Assert
            assertContains(replies.single(), "Invalid project configuration in AGENTS.md")
            assertEquals(listOf("old"), store.load(conversation).messages.map { it.id })
            assertEquals(emptyList(), ingested)
            assertEquals(emptyList(), executed)
            assertEquals(emptyList(), lifecycle)
        }

        @Test
        fun `corrected project configuration lets the original request run once`() = runBlocking {
            val config = config()
            val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
            val sessions = conversationManager(config, store)
            val conversation = ConversationId("C123", "thread")
            val paths =
                virtualPathsFactory(config, ChatPlatform.SLACK).forConversation(conversation)
            val file = paths.projectRoot.resolve("AGENTS.md")
            Files.writeString(file, "---\ntags: engineering\n---\nInstructions")
            val replies = mutableListOf<String>()
            val executed = mutableListOf<RecordedTurn>()
            val coordinator =
                TurnCoordinator(
                    sessions,
                    participation(config),
                    AgentTurnExecutor { turn, _, _, _ ->
                        executed += turn
                        successfulResult()
                    },
                    StubSkillsCatalog(),
                )
            val chat = chat(replies, mutableListOf())
            coordinator.runIncoming(ChatConversationId("C123", "thread"), incoming(1), chat)
            Files.writeString(
                file,
                "---\ntags: [engineering, productA]\n---\nCorrected instructions",
            )

            coordinator.runIncoming(ChatConversationId("C123", "thread"), incoming(1), chat)

            assertEquals(
                ProjectContext(setOf("engineering", "productA"), "Corrected instructions"),
                executed.single().context.conversation.project,
            )
            assertEquals(
                listOf("m1"),
                store
                    .load(conversation)
                    .messages
                    .filter { it.role == SessionMessageRole.USER }
                    .map { it.id },
            )
            assertEquals(2, replies.size)
            assertEquals("done", replies.last())
        }

        @Test
        fun `scheduled request with invalid project configuration leaves session unrecorded`() =
            runBlocking {
                val config = config()
                val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
                val sessions = conversationManager(config, store)
                val conversation = ConversationId("C123", "scheduled_32_first")
                val paths =
                    virtualPathsFactory(config, ChatPlatform.SLACK).forConversation(conversation)
                Files.writeString(
                    paths.projectRoot.resolve("AGENTS.md"),
                    "---\ntags: engineering\n---\nInstructions",
                )
                val replies = mutableListOf<String>()
                val executed = mutableListOf<RecordedTurn>()
                val coordinator =
                    TurnCoordinator(
                        sessions,
                        participation(config),
                        AgentTurnExecutor { turn, _, _, _ ->
                            executed += turn
                            successfulResult()
                        },
                        StubSkillsCatalog(),
                    )

                coordinator.run(
                    TurnTrigger.Automated(
                        conversation,
                        testAutomation(),
                        chat(replies, mutableListOf()),
                        1,
                        ChatDestination.Channel("C123"),
                    )
                )

                assertContains(replies.single(), "Invalid project configuration in AGENTS.md")
                assertFalse(store.exists(conversation))
                assertEquals(emptyList(), executed)
            }
    }

    @Nested
    inner class CooperativeStop {
        @Test
        fun `user is notified of stopping only after running work finishes and activity ends`() =
            runBlocking {
                withTimeout(10_000) {
                    // Arrange
                    val config = config()
                    val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
                    val sessions = conversationManager(config, store)
                    val started = CompletableDeferred<Unit>()
                    val finish = CompletableDeferred<Unit>()
                    val cleaningUp = CompletableDeferred<Unit>()
                    val finishCleanup = CompletableDeferred<Unit>()
                    val acknowledging = CompletableDeferred<Unit>()
                    val finishAck = CompletableDeferred<Unit>()
                    val replies = mutableListOf<String>()
                    val events = mutableListOf<String>()
                    val chat =
                        chat(
                            replies,
                            mutableListOf(),
                            outputEvents = events,
                            onFailed = {
                                cleaningUp.complete(Unit)
                                finishCleanup.await()
                            },
                            onDeliver = {
                                acknowledging.complete(Unit)
                                finishAck.await()
                            },
                        )
                    val coordinator =
                        TurnCoordinator(
                            sessions,
                            participation(config),
                            AgentTurnExecutor { _, _, _, steering ->
                                started.complete(Unit)
                                finish.await()
                                events += "work finished"
                                check(steering.stopRequested())
                                TurnExecutionResult.Stopped(AgentStats("normal", AgentUsageStats()))
                            },
                            StubSkillsCatalog(),
                        )
                    val conversation = ConversationId("C123", "thread")
                    val inbox = testInbox(this, coordinator, chat, conversation)
                    assertTrue(inbox.enqueue(conversation, incoming(1)))
                    started.await()
                    assertTrue(inbox.enqueue(conversation, incoming(2)))

                    // Act
                    inbox.requestStop(conversation.lockKey())
                    val repliesDuringWork = replies.toList()
                    finish.complete(Unit)
                    cleaningUp.await()
                    val acceptedDuringCleanup = inbox.enqueue(conversation, incoming(3))
                    finishCleanup.complete(Unit)
                    acknowledging.await()
                    val acceptedDuringAck = inbox.enqueue(conversation, incoming(4))
                    finishAck.complete(Unit)
                    coroutineContext.job.children.toList().joinAll()

                    // Assert
                    assertEquals(emptyList(), repliesDuringWork)
                    assertFalse(acceptedDuringCleanup)
                    assertFalse(acceptedDuringAck)
                    assertEquals(listOf("🫡 Stop received. Tools down."), replies)
                    assertEquals(
                        listOf(
                            "work finished",
                            "activity ended",
                            "notification: 🫡 Stop received. Tools down.",
                        ),
                        events,
                    )
                    assertStoppedMessages(store.load(conversation).messages)
                }
            }

        @Test
        fun `stop returned by steering drain ends work without a normal reply`() = runBlocking {
            // Arrange
            val config = config()
            val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
            val sessions = conversationManager(config, store)
            val replies = mutableListOf<String>()
            val coordinator =
                TurnCoordinator(
                    sessions,
                    participation(config),
                    AgentTurnExecutor { _, _, _, steer ->
                        steer.drain()
                        if (steer.stopRequested())
                            TurnExecutionResult.Stopped(AgentStats("normal", AgentUsageStats()))
                        else successfulResult()
                    },
                    StubSkillsCatalog(),
                )

            // Act
            coordinator.run(
                TurnTrigger.Incoming(
                    ConversationId("C123", "thread"),
                    events(ChatConversationId("C123", "thread"), listOf(incoming(1))),
                    chat(replies, mutableListOf()),
                ),
                SteeringInbox { SteeringInput.StopRequested },
            )

            // Assert
            assertEquals(listOf("🫡 Stop received. Tools down."), replies)
            assertStoppedMessages(store.load(ConversationId("C123", "thread")).messages)
        }

        @Test
        fun `completed answer is delivered without a stopped notification even when stop was requested`() =
            runBlocking {
                withTimeout(10_000) {
                    // Arrange
                    val config = config()
                    val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
                    val replies = mutableListOf<String>()
                    val started = CompletableDeferred<Unit>()
                    val finish = CompletableDeferred<Unit>()
                    val coordinator =
                        TurnCoordinator(
                            conversationManager(config, store),
                            participation(config),
                            AgentTurnExecutor { _, _, _, _ ->
                                started.complete(Unit)
                                finish.await()
                                successfulResult()
                            },
                            StubSkillsCatalog(),
                        )
                    val conversation = ConversationId("C123", "thread")
                    val inbox =
                        testInbox(this, coordinator, chat(replies, mutableListOf()), conversation)
                    assertTrue(inbox.enqueue(conversation, incoming(1)))
                    started.await()
                    assertTrue(inbox.enqueue(conversation, incoming(2)))

                    // Act
                    inbox.requestStop(conversation.lockKey())
                    finish.complete(Unit)
                    coroutineContext.job.children.toList().joinAll()

                    // Assert
                    assertEquals(listOf("done"), replies)
                    val inputs =
                        store.load(conversation).messages.filter {
                            it.role == SessionMessageRole.USER
                        }
                    assertEquals(listOf("m1" to true), inputs.map { it.id to it.replied })
                }
            }
    }

    private fun assertStoppedMessages(messages: List<SessionMessage>) {
        assertEquals(
            "USER_STOPPED",
            messages.single { it.role == SessionMessageRole.USER }.skippedReason,
        )
        assertEquals(SessionMessageRole.ASSISTANT, messages.last().role)
        assertEquals("🫡 Stop received. Tools down.", messages.last().text)
    }

    private fun testInbox(
        scope: CoroutineScope,
        coordinator: TurnCoordinator,
        chat: ChatPlatformAdapter,
        conversation: ConversationId,
    ): Inbox {
        val projects = InMemoryProjectsRepository()
        projects.addIfAbsent(
            Project("project", chat.platform, "Project", conversation.channelId, Instant.EPOCH)
        )
        val sessions = InMemorySessionsRepository()
        sessions.insert(
            conversation.lockKey(),
            checkNotNull(projects.findByUid("project")?.id),
            Instant.EPOCH,
        )
        return Inbox(
            SidekickCoroutineScope(scope),
            InMemoryInboxRepository(sessions),
            sessions,
            projects,
            findChat = { chat },
        ) { id, batch, adapter, steering ->
            coordinator.run(TurnTrigger.Incoming(id, batch, adapter), steering)
        }
    }

    private suspend fun Inbox.enqueue(id: ConversationId, message: IncomingMessage): Boolean =
        enqueue(
            id.lockKey(),
            Inbox.CHAT_MESSAGE,
            Json.encodeToJsonElement(ChatMessageEvent(id.channelId, id.threadId, message)),
        )

    @Nested
    inner class Steering {
        @Test
        fun `steering reacts to each consumed input and sends one reply`() = runBlocking {
            withTimeout(5_000) {
                // Arrange
                val config = config()
                val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
                val started = CompletableDeferred<Unit>()
                val drain = CompletableDeferred<Unit>()
                val recorded = CompletableDeferred<RecordedTurn>()
                val chat = StubChatAdapter()
                val coordinator =
                    TurnCoordinator(
                        conversationManager(config, store),
                        participation(config),
                        AgentTurnExecutor { _, _, _, steering ->
                            started.complete(Unit)
                            drain.await()
                            recorded.complete(checkNotNull(steering.drain()))
                            successfulResult()
                        },
                        StubSkillsCatalog(),
                    )
                val dm = ChatConversationId("D123")
                val session = ConversationId("D123", "m1")
                val thread = ChatConversationId("C456", "routed-thread")
                val trigger = IncomingMessageType.ASSISTANT_MESSAGE
                val first = incoming(1).copy(type = trigger)
                val third = incoming(3).copy(type = trigger)
                val second = incoming(2).copy(type = trigger)
                val job = SupervisorJob()
                SidekickCoroutineScope(CoroutineScope(job)).use { scope ->
                    val queue = testQueue(scope, coordinator, chat)
                    queue.enqueue(dm, session, first)
                    started.await()

                    // Act
                    queue.enqueue(thread, session, third)
                    queue.enqueue(thread, session, second)
                    drain.complete(Unit)
                    val steered = recorded.await()
                    job.children.toList().forEach { it.join() }

                    // Assert
                    assertEquals(listOf("m1", "m3", "m2"), steered.messages.map { it.id })
                    assertEquals("m3", steered.context.lastMessageId)
                    assertEquals(ChatSourceScope("D123"), steered.context.chatSource)
                    assertEquals(1, chat.replies.size)
                    val rootEvent = ChatMessageEvent("D123", null, first)
                    assertEquals(listOf(rootEvent), chat.openedEvents)
                    val reacted =
                        listOf(
                            rootEvent,
                            ChatMessageEvent("C456", "routed-thread", third),
                            ChatMessageEvent("C456", "routed-thread", second),
                        )
                    assertEquals(reacted, chat.processingEvents)
                    assertEquals(reacted, chat.completedEvents)
                }
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = [false, true])
        fun `steered inputs share the active turn outcome while input after the final drain starts another turn`(
            fails: Boolean
        ) = runBlocking {
            withTimeout(10_000) {
                // Arrange
                val config = config()
                val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
                val sessions = conversationManager(config, store)
                val started = Channel<RecordedTurn>(Channel.UNLIMITED)
                val updated = Channel<RecordedTurn>(Channel.UNLIMITED)
                val drain = CompletableDeferred<Unit>()
                val finish = CompletableDeferred<Unit>()
                val completed = CompletableDeferred<Unit>()
                val replies = mutableListOf<String>()
                val events = mutableListOf<Pair<String, String>>()
                val classifier = mock(LlmParticipationClassifier::class.java)
                val participation =
                    TurnParticipation(config, DeterministicParticipationClassifier(), classifier)
                val coordinator =
                    TurnCoordinator(
                        sessions,
                        participation,
                        AgentTurnExecutor { turn, _, _, steer ->
                            started.send(turn)
                            if (turn.messages.first().id == "m1") {
                                drain.await()
                                updated.send(checkNotNull(steer.drain()))
                                finish.await()
                                if (fails) error("model failed after steering")
                            }
                            successfulResult()
                        },
                        StubSkillsCatalog(reviewSkills()),
                    )
                val chat =
                    chat(
                        replies,
                        mutableListOf(),
                        messageLifecycle = events,
                        onCompleted = { if (it.id == "m4") completed.complete(Unit) },
                    )
                SidekickCoroutineScope().use { scope ->
                    val queue = testQueue(scope, coordinator, chat)
                    val conversation = ChatConversationId("C123", "thread")
                    val sessionId = ConversationId("C123", "thread")

                    // Act
                    queue.enqueue(conversation, sessionId, incoming(1))
                    val initial = started.receive()
                    steeringMessages().forEach { queue.enqueue(conversation, sessionId, it) }
                    drain.complete(Unit)
                    val steered = updated.receive()
                    assertSteeredInput(initial, steered)
                    queue.enqueue(conversation, sessionId, incoming(4))
                    finish.complete(Unit)
                    assertEquals(listOf("m4"), started.receive().messages.map { it.id })
                    completed.await()
                }

                // Assert
                assertSteeredOutcome(store, replies, events, fails)
                verifyNoInteractions(classifier)
            }
        }

        @Test
        fun `delivery failure removes processing reactions from initial and steered inputs`() =
            runBlocking {
                // Arrange
                val config = config()
                val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
                val sessions = conversationManager(config, store)
                val events = mutableListOf<Pair<String, String>>()
                val base = chat(mutableListOf(), mutableListOf(), messageLifecycle = events)
                val chat =
                    object : ChatPlatformAdapter by base {
                        override fun openTurn(event: ChatMessageEvent) =
                            base
                                .openTurn(event)
                                .copy(
                                    delivery =
                                        object : ResponseDelivery {
                                            override suspend fun deliver(
                                                response: AgentResponse,
                                                metadata: ResponseMetadata,
                                            ): PublishedMessage = error("delivery failed")
                                        }
                                )
                    }
                val coordinator =
                    TurnCoordinator(
                        sessions,
                        participation(config),
                        AgentTurnExecutor { _, _, _, steer ->
                            steer.drain()
                            successfulResult()
                        },
                        StubSkillsCatalog(),
                    )

                // Act
                assertFailsWith<IllegalStateException> {
                    coordinator.run(
                        TurnTrigger.Incoming(
                            ConversationId("C123", "thread"),
                            events(
                                ChatConversationId("C123", "thread"),
                                listOf(incoming(1)),
                            ),
                            chat,
                        ),
                        SteeringInbox {
                            SteeringInput.Messages(
                                events(ChatConversationId("C123", "thread"), listOf(incoming(2)))
                            )
                        },
                    )
                }

                // Assert
                assertEquals(
                    listOf(
                        "m1" to "processing",
                        "m2" to "processing",
                        "m1" to "failed",
                        "m2" to "failed",
                    ),
                    events,
                )
                val saved = store.load(ConversationId("C123", "thread"))
                assertEquals(listOf("m1", "m2"), saved.messages.map { it.id })
                assertEquals(listOf(null, null), saved.messages.map { it.replied })
            }

        @Test
        fun `successive steering drains extend the same turn and complete every input once`() =
            runBlocking {
                // Arrange
                val config = config()
                val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
                val sessions = conversationManager(config, store)
                val pending =
                    ArrayDeque(listOf(listOf(incoming(2)), listOf(incoming(3)), emptyList()))
                val turns = mutableListOf<RecordedTurn>()
                val replies = mutableListOf<String>()
                val coordinator =
                    TurnCoordinator(
                        sessions,
                        participation(config),
                        AgentTurnExecutor { initial, _, _, steer ->
                            turns += initial
                            repeat(3) { steer.drain()?.let { turns += it } }
                            successfulResult()
                        },
                        StubSkillsCatalog(),
                    )

                // Act
                coordinator.run(
                    TurnTrigger.Incoming(
                        ConversationId("C123", "thread"),
                        events(ChatConversationId("C123", "thread"), listOf(incoming(1))),
                        chat(replies, mutableListOf()),
                    ),
                    SteeringInbox {
                        SteeringInput.Messages(
                            events(ChatConversationId("C123", "thread"), pending.removeFirst())
                        )
                    },
                )

                // Assert
                assertEquals(
                    listOf(listOf("m1"), listOf("m1", "m2"), listOf("m1", "m2", "m3")),
                    turns.map { it.messages.map { message -> message.id } },
                )
                assertEquals(1, turns.map { it.context.turnId }.distinct().size)
                assertEquals(1, replies.size)
                assertEquals(
                    listOf(true, true, true),
                    store
                        .load(ConversationId("C123", "thread"))
                        .messages
                        .filter { it.role == SessionMessageRole.USER }
                        .map { it.replied },
                )
            }
    }

    private fun assertSteeredOutcome(
        store: FilesystemConversationStateStore,
        replies: List<String>,
        events: List<Pair<String, String>>,
        fails: Boolean,
    ) {
        val saved = store.load(ConversationId("C123", "thread"))
        val users = saved.messages.filter { it.role == SessionMessageRole.USER }
        assertEquals(listOf("m1", "m2", "m3", "m4"), users.map { it.id })
        assertEquals(listOf(!fails, !fails, !fails, true), users.map { it.replied })
        assertEquals(
            if (fails) listOf("AGENT_FAILURE", "AGENT_FAILURE", "AGENT_FAILURE", null)
            else List(4) { null },
            users.map { it.skippedReason },
        )
        val outcome = if (fails) "failed" else "completed"
        assertEquals(
            listOf(
                "m1" to "processing",
                "m2" to "processing",
                "m3" to "processing",
                "m1" to outcome,
                "m2" to outcome,
                "m3" to outcome,
                "m4" to "processing",
                "m4" to "completed",
            ),
            events,
        )
        assertEquals(2, replies.size)
        assertEquals(
            if (fails) 1 else 2,
            saved.messages.count { it.role == SessionMessageRole.ASSISTANT },
        )
        assertEquals(if (fails) 11L else 22L, saved.stats.consumedInputTokens)
        assertEquals(if (fails) 7L else 14L, saved.stats.consumedOutputTokens)
    }

    private fun reviewSkills() =
        SkillCatalog(
            listOf(
                Skill(
                    "review",
                    "Review changes",
                    dir.resolve("review"),
                    disableModelInvocation = false,
                    userInvocable = true,
                )
            )
        )

    private fun steeringMessages() =
        (2..3).map { index ->
            incoming(
                    index,
                    "/review ${if (index == 2) "What about latency?" else "Actually, staging"}",
                    IncomingMessageType.PASSIVE_MESSAGE,
                )
                .copy(
                    sender = MessageAuthor(if (index == 2) "U123" else "bob", "User"),
                    files =
                        (1..6).map { number ->
                            IncomingChatFile(
                                "f$index-$number",
                                "report.txt",
                                "text/plain",
                                "txt",
                                "https://files/report",
                                "https://chat/report",
                                "/data/$index-$number.txt",
                            )
                        },
                )
        }

    private fun assertSteeredInput(initial: RecordedTurn, steered: RecordedTurn) {
        assertEquals(initial.context.turnId, steered.context.turnId)
        assertEquals(listOf("m1", "m2", "m3"), steered.messages.map { it.id })
        assertEquals("m3", steered.context.lastMessageId)
        assertEquals(
            listOf("review", "review"),
            steered.messages.drop(1).map { it.explicitSkillInvocation?.skillName },
        )
        assertEquals(listOf(5, 5), steered.messages.drop(1).map { it.fileIds.size })
        assertEquals(10, steered.context.sessionFiles.size)
        assertEquals("bob", steered.messages.last().author?.username)
    }

    @Nested
    inner class BatchLifecycle {
        @ParameterizedTest
        @ValueSource(booleans = [true, false])
        fun `each responding input receives processing and its own completion or failure reaction`(
            fails: Boolean
        ) = runBlocking {
            // Arrange
            val config = config()
            val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
            val sessions = conversationManager(config, store)
            val events = mutableListOf<Pair<String, String>>()
            val seen = mutableListOf<List<String>>()
            val coordinator =
                TurnCoordinator(
                    sessions,
                    participation(config),
                    AgentTurnExecutor { turn, _, _, _ ->
                        seen += turn.messages.map { it.id }
                        if (fails) error("model unavailable")
                        TurnExecutionResult.Completed(
                            AgentResponse("done"),
                            AgentStats("normal", AgentUsageStats()),
                        )
                    },
                    StubSkillsCatalog(),
                )
            val messages =
                (1..2).map { index ->
                    IncomingMessage(
                        "m$index",
                        index.toLong(),
                        MessageAuthor("U123", "User"),
                        "help",
                        IncomingMessageType.EXPLICIT_MENTION,
                    )
                }

            // Act
            coordinator.run(
                TurnTrigger.Incoming(
                    ConversationId("C123", "thread"),
                    events(ChatConversationId("C123", "thread"), messages),
                    chat(mutableListOf(), mutableListOf(), messageLifecycle = events),
                )
            )

            // Assert
            val outcome = if (fails) "failed" else "completed"
            assertEquals(
                listOf(
                    "m1" to "processing",
                    "m2" to "processing",
                    "m1" to outcome,
                    "m2" to outcome,
                ),
                events,
            )
            assertEquals(listOf(listOf("m1", "m2")), seen)
        }
    }

    @Nested
    inner class BatchOutcomes {
        @Test
        fun `file limit applies per message while one agent execution receives both sets of attachments`() =
            runBlocking {
                // Arrange
                val config = config()
                val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
                val sessions = conversationManager(config, store)
                val observed = mutableListOf<RecordedTurn>()
                val coordinator =
                    TurnCoordinator(
                        sessions,
                        participation(config),
                        AgentTurnExecutor { turn, _, _, _ ->
                            observed += turn
                            successfulResult()
                        },
                        StubSkillsCatalog(),
                    )
                val messages =
                    (1..2).map { index ->
                        incoming(index)
                            .copy(
                                files =
                                    (1..6).map { number ->
                                        IncomingChatFile(
                                            "f$index-$number",
                                            "file.txt",
                                            "text/plain",
                                            "txt",
                                            "https://files.example/file",
                                            "https://chat.example/file",
                                            "/data/session/$index-$number.txt",
                                        )
                                    }
                            )
                    }

                // Act
                coordinator.run(
                    TurnTrigger.Incoming(
                        ConversationId("C123", "thread"),
                        events(ChatConversationId("C123", "thread"), messages),
                        chat(mutableListOf(), mutableListOf()),
                    )
                )

                // Assert
                val turn = observed.single()
                assertEquals(listOf("m1", "m2"), turn.messages.map { it.id })
                assertEquals((1..5).map { "f1-$it" }, turn.messages[0].fileIds)
                assertEquals((1..5).map { "f2-$it" }, turn.messages[1].fileIds)
                assertEquals(10, turn.context.sessionFiles.size)
                assertEquals("m2", turn.context.lastMessageId)
                assertEquals(
                    2,
                    store.load(ConversationId("C123", "thread")).messages.count {
                        it.role == SessionMessageRole.USER && it.replied == true
                    },
                )
            }

        @Test
        fun `all acknowledgment batch is recorded and skipped without a reply or reactions`() =
            runBlocking {
                // Arrange
                val config = config()
                val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
                val sessions = conversationManager(config, store)
                val conversation = ConversationId("C123", "thread")
                sessions.recordIncomingMessages(
                    conversation,
                    false,
                    { emptyList() },
                    listOf(
                        com.github.uncomplexco.sidekick.application.conversation.SessionMessage(
                            "old",
                            SessionMessageRole.USER,
                            MessageAuthor("U123", "User"),
                            "existing",
                            createdAtMs = 0,
                        )
                    ),
                    emptyList(),
                    sessions.resolveProjectContext(conversation),
                )
                val replies = mutableListOf<String>()
                val events = mutableListOf<String>()
                val coordinator =
                    TurnCoordinator(
                        sessions,
                        participation(config),
                        AgentTurnExecutor { _, _, _, _ -> error("Skipped batch must not execute") },
                        StubSkillsCatalog(),
                    )

                // Act
                coordinator.run(
                    TurnTrigger.Incoming(
                        conversation,
                        events(
                            ChatConversationId("C123", "thread"),
                            listOf(
                                incoming(1, "thanks", IncomingMessageType.PASSIVE_MESSAGE),
                                incoming(2, "got it", IncomingMessageType.PASSIVE_MESSAGE),
                            ),
                        ),
                        chat(replies, events),
                    )
                )

                // Assert
                val users = store.load(conversation).messages.filter { it.id != "old" }
                assertEquals(listOf(false, false), users.map { it.replied })
                assertEquals(
                    listOf("ACKNOWLEDGMENT", "ACKNOWLEDGMENT"),
                    users.map { it.skippedReason },
                )
                assertEquals(emptyList(), replies)
                assertEquals(emptyList(), events)
            }
    }

    @Nested
    inner class QueueBatching {
        @Test
        fun `blocked conversation does not prevent another conversation from completing`() =
            runBlocking {
                withTimeout(10_000) {
                    // Arrange
                    val config = config()
                    val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
                    val sessions = conversationManager(config, store)
                    val started = CompletableDeferred<Unit>()
                    val release = CompletableDeferred<Unit>()
                    val otherCompleted = CompletableDeferred<Unit>()
                    val blockedCompleted = CompletableDeferred<Unit>()
                    val coordinator =
                        TurnCoordinator(
                            sessions,
                            participation(config),
                            AgentTurnExecutor { turn, _, _, _ ->
                                if (
                                    turn.context.conversation.conversationId.threadId == "blocked"
                                ) {
                                    started.complete(Unit)
                                    release.await()
                                }
                                successfulResult()
                            },
                            StubSkillsCatalog(),
                        )
                    SidekickCoroutineScope().use { scope ->
                        val completion = mapOf("m1" to blockedCompleted, "m2" to otherCompleted)
                        val chat =
                            chat(
                                mutableListOf(),
                                mutableListOf(),
                                onCompleted = { completion.getValue(it.id).complete(Unit) },
                            )
                        val queue = testQueue(scope, coordinator, chat)

                        // Act
                        queue.enqueue(
                            ChatConversationId("C123", "blocked"),
                            ConversationId("C123", "blocked"),
                            incoming(1),
                        )
                        started.await()
                        queue.enqueue(
                            ChatConversationId("C123", "other"),
                            ConversationId("C123", "other"),
                            incoming(2),
                        )
                        otherCompleted.await()

                        // Assert
                        val otherMessage =
                            store.load(ConversationId("C123", "other")).messages.first {
                                it.id == "m2"
                            }
                        assertEquals(true, otherMessage.replied)
                        assertEquals(
                            null,
                            store.load(ConversationId("C123", "blocked")).messages.single().replied,
                        )
                        release.complete(Unit)
                        blockedCompleted.await()
                    }
                }
            }

        @Test
        fun `queued messages form one next turn and messages arriving during it wait for the following turn`() =
            runBlocking {
                withTimeout(10_000) {
                    // Arrange
                    val config = config()
                    val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
                    val sessions = conversationManager(config, store)
                    val observed = Channel<List<String>>(Channel.UNLIMITED)
                    val proceed = Channel<Unit>(Channel.UNLIMITED)
                    val completed = CompletableDeferred<Unit>()
                    val replies = mutableListOf<String>()
                    val coordinator =
                        TurnCoordinator(
                            sessions,
                            participation(config),
                            AgentTurnExecutor { turn, _, _, _ ->
                                observed.send(turn.messages.map { it.id })
                                proceed.receive()
                                successfulResult()
                            },
                            StubSkillsCatalog(),
                        )
                    val chat =
                        chat(
                            replies,
                            mutableListOf(),
                            onCompleted = { if (it.id == "m4") completed.complete(Unit) },
                        )
                    val conversation = ChatConversationId("C123", "thread")
                    val sessionId = ConversationId("C123", "thread")
                    SidekickCoroutineScope().use { scope ->
                        val queue = testQueue(scope, coordinator, chat)

                        // Act / Assert
                        queue.enqueue(conversation, sessionId, incoming(1))
                        assertEquals(listOf("m1"), observed.receive())
                        queue.enqueue(conversation, sessionId, incoming(2))
                        queue.enqueue(conversation, sessionId, incoming(3))
                        proceed.send(Unit)
                        assertEquals(listOf("m2", "m3"), observed.receive())
                        queue.enqueue(conversation, sessionId, incoming(4))
                        proceed.send(Unit)
                        assertEquals(listOf("m4"), observed.receive())
                        proceed.send(Unit)
                        completed.await()
                    }
                    val saved = store.load(ConversationId("C123", "thread"))
                    assertEquals(3, replies.size)
                    assertEquals(
                        3,
                        saved.messages.count { it.role == SessionMessageRole.ASSISTANT },
                    )
                    assertEquals(
                        listOf(true, true, true, true),
                        saved.messages
                            .filter { it.role == SessionMessageRole.USER }
                            .map { it.replied },
                    )
                    assertEquals(33L, saved.stats.consumedInputTokens)
                    assertEquals(21L, saved.stats.consumedOutputTokens)
                }
            }
    }

    private fun incoming(
        index: Int,
        text: String = "help",
        type: IncomingMessageType = IncomingMessageType.EXPLICIT_MENTION,
    ) = IncomingMessage("m$index", index.toLong(), MessageAuthor("U123", "User"), text, type)

    private fun successfulResult() =
        TurnExecutionResult.Completed(
            AgentResponse("done"),
            AgentStats("normal", AgentUsageStats(inputTokenCount = 11, outputTokenCount = 7)),
        )

    @Test
    fun `scheduled turn runs directly in isolated session`() = runBlocking {
        // Arrange
        val config = config()
        val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
        val manager = conversationManager(config, store)
        val replies = mutableListOf<String>()
        val seenConversationIds = mutableListOf<ConversationId>()
        val executor =
            TurnCoordinator(
                sessions = manager,
                participation = participation(config),
                agent =
                    AgentTurnExecutor { turn, _, _, _ ->
                        seenConversationIds += turn.context.conversation.conversationId
                        assertEquals("Run the report", turn.messages.single().text)
                        assertTrue(turn.context.headless)
                        TurnExecutionResult.Completed(
                            AgentResponse("done"),
                            AgentStats("normal", AgentUsageStats()),
                        )
                    },
                skills = StubSkillsCatalog(),
            )
        val automation = testAutomation()
        val first = ConversationId("C123", "scheduled_32_first")
        val second = ConversationId("C123", "scheduled_32_second")

        // Act
        executor.run(
            TurnTrigger.Automated(
                first,
                automation,
                chat(replies, mutableListOf()),
                startedAtMs = 1_000,
                destination = ChatDestination.Channel("C123"),
            )
        )
        executor.run(
            TurnTrigger.Automated(
                second,
                automation,
                chat(replies, mutableListOf()),
                startedAtMs = 2_000,
                destination = ChatDestination.Channel("C123"),
            )
        )

        // Assert
        assertEquals(listOf(first, second), seenConversationIds)
        assertEquals(listOf("done", "done"), replies)
        assertEquals(2, store.load(first).messages.size)
        assertEquals(2, store.load(second).messages.size)
        assertEquals(
            "automation-32",
            store
                .load(first)
                .messages
                .single { it.role == SessionMessageRole.USER }
                .author
                ?.username,
        )
    }

    @Test
    fun `posts temporary failure reply and marks message skipped when agent fails`() = runBlocking {
        // Arrange
        val config = config()
        val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
        val manager = conversationManager(config, store)
        val replies = mutableListOf<String>()
        val lifecycle = mutableListOf<String>()
        val statusLines = mutableListOf<String?>()
        val executor =
            TurnCoordinator(
                sessions = manager,
                participation = participation(config),
                agent =
                    AgentTurnExecutor { _, _, _, _ ->
                        error("OpenRouter API error: 429 Too Many Requests")
                    },
                skills = StubSkillsCatalog(),
            )
        val chat = chat(replies, lifecycle, statusLines)
        val message =
            IncomingMessage(
                id = "1700000000.000",
                createdAtMs = 1,
                sender = MessageAuthor(username = "U123", fullName = "User"),
                text = "<@USIDEKICK> help",
                type = IncomingMessageType.EXPLICIT_MENTION,
            )

        // Act
        executor.runIncoming(ChatConversationId("C123"), message, chat)

        // Assert
        assertEquals(1, replies.size)
        assertEquals(":warning: OpenRouter API error: 429 Too Many Requests", replies.single())
        assertEquals(listOf<String?>("`[runtime failure]`"), statusLines)
        val state = store.load(ConversationId("C123", "1700000000.000"))
        val savedMessage = state.messages.single { it.id == message.id }
        assertEquals("AGENT_FAILURE", savedMessage.skippedReason)
        assertFalse(savedMessage.replied == true)
        assertEquals(emptyList(), state.messages.filter { it.role == SessionMessageRole.ASSISTANT })
        assertEquals(listOf("processing", "failed"), lifecycle)
    }

    @Test
    fun `delivers reply attachments and removes staged files`() = runBlocking {
        // Arrange
        val config = config()
        val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
        val manager = conversationManager(config, store)
        val stagedFile = dir.resolve("staged/report.csv")
        Files.createDirectories(stagedFile.parent)
        Files.writeString(stagedFile, "report\n")
        val attachment =
            ReplyAttachment(stagedFile, "report.csv", "text/csv", Files.size(stagedFile))
        val delivered = mutableListOf<AgentResponse>()
        val deliveredStats = mutableListOf<TurnStats?>()
        val lifecycle = mutableListOf<String>()
        val executor =
            TurnCoordinator(
                sessions = manager,
                participation = participation(config),
                agent =
                    AgentTurnExecutor { _, _, _, _ ->
                        TurnExecutionResult.Completed(
                            response = AgentResponse("Attached the report.", listOf(attachment)),
                            stats =
                                AgentStats(
                                    profileName = "normal",
                                    usage =
                                        AgentUsageStats(
                                            inputTokenCount = 1_200,
                                            outputTokenCount = 345,
                                        ),
                                ),
                        )
                    },
                skills = StubSkillsCatalog(),
            )
        val chat =
            object : ChatPlatformAdapter {
                override val platform = ChatPlatform.SLACK
                override val botUsername = "USIDEKICK"

                override suspend fun loadChannelDetails(channelId: String) =
                    ChatChannelDetails(ChannelVisibility.PRIVATE)

                private val output =
                    object : TurnLifecycle, ResponseDelivery {
                        override fun begin() = Unit

                        override fun progress(text: String?) = Unit

                        override fun end() = Unit

                        override suspend fun markProcessing(event: ChatMessageEvent) {
                            lifecycle += "processing"
                        }

                        override suspend fun deliver(
                            response: AgentResponse,
                            metadata: ResponseMetadata,
                        ): PublishedMessage {
                            delivered += response
                            deliveredStats += (metadata as? ResponseMetadata.Turn)?.stats
                            return PublishedMessage("reply", 1)
                        }

                        override suspend fun markCompleted(event: ChatMessageEvent) {
                            lifecycle += "completed"
                        }

                        override suspend fun markFailed(event: ChatMessageEvent) {
                            lifecycle += "failed"
                        }
                    }

                override fun openTurn(event: ChatMessageEvent) = ChatTurn(output, output)

                override fun openTurn(destination: ChatDestination) = ChatTurn(output, output)

                override suspend fun ingestFiles(
                    conversationId: ConversationId,
                    files: List<IncomingChatFile>,
                ): List<IncomingChatFile> = files
            }
        val message =
            IncomingMessage(
                id = "1700000000.000",
                createdAtMs = 1,
                sender = MessageAuthor(username = "U123", fullName = "User"),
                text = "<@USIDEKICK> send the report",
                type = IncomingMessageType.EXPLICIT_MENTION,
            )

        // Act
        executor.runIncoming(ChatConversationId("C123"), message, chat)

        // Assert
        assertEquals(listOf(attachment), delivered.single().attachments)
        assertEquals(1_200, deliveredStats.single()?.inputTokenCount)
        assertEquals(345, deliveredStats.single()?.outputTokenCount)
        assertFalse(Files.exists(stagedFile))
        val state = store.load(ConversationId("C123", "1700000000.000"))
        assertEquals(1_200, state.stats.consumedInputTokens)
        assertEquals(345, state.stats.consumedOutputTokens)
        assertEquals(listOf("processing", "completed"), lifecycle)
        assertEquals(
            emptyList(),
            state.messages.single { it.role == SessionMessageRole.ASSISTANT }.fileIds,
        )
    }

    @Test
    fun `does not mark skipped messages as processing`() = runBlocking {
        // Arrange
        val config = config()
        val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
        val manager = conversationManager(config, store)
        val lifecycle = mutableListOf<String>()
        val executor =
            TurnCoordinator(
                sessions = manager,
                participation = participation(config),
                agent = AgentTurnExecutor { _, _, _, _ -> error("agent should not run") },
                skills = StubSkillsCatalog(),
            )
        val message =
            IncomingMessage(
                id = "1700000000.001",
                createdAtMs = 1,
                sender = MessageAuthor(username = "U123", fullName = "User"),
                text = "thanks",
                type = IncomingMessageType.ASSISTANT_MESSAGE,
            )

        // Act
        executor.runIncoming(
            ChatConversationId("D123", "1700000000.000"),
            message,
            chat(mutableListOf(), lifecycle),
        )

        // Assert
        assertEquals(emptyList(), lifecycle)
    }

    @Test
    fun `ends lifecycle even when begin throws`() = runBlocking {
        // Arrange
        val config = config()
        val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
        val manager = conversationManager(config, store)
        val events = mutableListOf<String>()
        val base = chat(mutableListOf(), mutableListOf())
        val failingBeginChat =
            object : ChatPlatformAdapter by base {
                override fun openTurn(event: ChatMessageEvent): ChatTurn {
                    val turn = base.openTurn(event)
                    return turn.copy(
                        lifecycle =
                            object : TurnLifecycle by turn.lifecycle {
                                override fun begin() {
                                    events += "begin"
                                    error("begin failed")
                                }

                                override fun end() {
                                    events += "end"
                                }
                            }
                    )
                }
            }
        val coordinator =
            TurnCoordinator(
                sessions = manager,
                participation = participation(config),
                agent = AgentTurnExecutor { _, _, _, _ -> error("agent should not run") },
                skills = StubSkillsCatalog(),
            )

        // Act / Assert
        assertFailsWith<IllegalStateException> {
            coordinator.runIncoming(
                ChatConversationId("C123", "thread"),
                incoming(1),
                failingBeginChat,
            )
        }
        assertEquals(listOf("begin", "end"), events)
    }

    @Test
    fun `thread batch seeds history when any message is an explicit mention`() = runBlocking {
        // Arrange
        val config = config()
        val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
        val manager = conversationManager(config, store)
        val historyLoads = mutableListOf<ConversationId>()
        val base = chat(mutableListOf(), mutableListOf())
        val trackingChat =
            object : ChatPlatformAdapter by base {
                override suspend fun loadHistory(
                    event: ChatMessageEvent,
                    conversationId: ConversationId,
                ): List<ChatMessage> {
                    historyLoads += conversationId
                    return emptyList()
                }
            }
        val coordinator =
            TurnCoordinator(
                sessions = manager,
                participation = participation(config),
                agent = AgentTurnExecutor { _, _, _, _ -> successfulResult() },
                skills = StubSkillsCatalog(),
            )
        val conversation = ConversationId("C123", "thread")

        // Act
        coordinator.run(
            TurnTrigger.Incoming(
                conversation,
                events(
                    ChatConversationId("C123", "thread"),
                    listOf(
                        incoming(1, "hello", IncomingMessageType.PASSIVE_MESSAGE),
                        incoming(2, "<@USIDEKICK> help", IncomingMessageType.EXPLICIT_MENTION),
                    ),
                ),
                trackingChat,
            )
        )

        // Assert
        assertEquals(listOf(conversation), historyLoads)
    }

    private fun conversationManager(
        config: AgentConfig,
        store: FilesystemConversationStateStore,
    ): SessionManager =
        SessionManager(
            store,
            virtualPathsFactory(config, ChatPlatform.SLACK),
            SessionContextCompactor(
                summarizer = { _, _, messages -> "summary for ${messages.size} messages" }
            ),
            ProjectContexts(),
        )

    private fun config(): AgentConfig =
        AgentConfig(
                "Sidekick",
                dir.resolve("state").toString(),
                dir.resolve("workspace").toString(),
            )
            .also { it.botUsername = "USIDEKICK" }

    private fun participation(config: AgentConfig): TurnParticipation =
        TurnParticipation(
            config,
            DeterministicParticipationClassifier(),
            mock(LlmParticipationClassifier::class.java) {
                error("classifier should not run")
            },
        )

    private fun chat(
        replies: MutableList<String>,
        lifecycle: MutableList<String>,
        statusLines: MutableList<String?> = mutableListOf(),
        messageLifecycle: MutableList<Pair<String, String>> = mutableListOf(),
        onCompleted: (IncomingMessage) -> Unit = {},
        outputEvents: MutableList<String>? = null,
        ingestedFiles: MutableList<List<IncomingChatFile>> = mutableListOf(),
        onFailed: suspend () -> Unit = {},
        onDeliver: suspend () -> Unit = {},
    ): ChatPlatformAdapter =
        object : ChatPlatformAdapter {
            override val platform = ChatPlatform.SLACK
            override val botUsername = "USIDEKICK"

            override suspend fun loadChannelDetails(channelId: String) =
                ChatChannelDetails(ChannelVisibility.PRIVATE)

            private val output =
                object : TurnLifecycle, ResponseDelivery {
                    override fun begin() = Unit

                    override fun progress(text: String?) = Unit

                    override fun end() {
                        outputEvents?.add("activity ended")
                    }

                    override suspend fun markProcessing(event: ChatMessageEvent) {
                        lifecycle += "processing"
                        messageLifecycle += event.message.id to "processing"
                    }

                    override suspend fun deliver(
                        response: AgentResponse,
                        metadata: ResponseMetadata,
                    ): PublishedMessage {
                        onDeliver()
                        outputEvents?.add("notification: ${response.text}")
                        replies += response.text
                        statusLines +=
                            if (metadata == ResponseMetadata.RuntimeFailure) {
                                "`[runtime failure]`"
                            } else {
                                null
                            }
                        return PublishedMessage("reply-${replies.size}", replies.size.toLong())
                    }

                    override suspend fun markCompleted(event: ChatMessageEvent) {
                        lifecycle += "completed"
                        messageLifecycle += event.message.id to "completed"
                        onCompleted(event.message)
                    }

                    override suspend fun markFailed(event: ChatMessageEvent) {
                        onFailed()
                        lifecycle += "failed"
                        messageLifecycle += event.message.id to "failed"
                    }
                }

            override fun openTurn(event: ChatMessageEvent) = ChatTurn(output, output)

            override fun openTurn(destination: ChatDestination) = ChatTurn(output, output)

            override suspend fun ingestFiles(
                conversationId: ConversationId,
                files: List<IncomingChatFile>,
            ): List<IncomingChatFile> = files.also { ingestedFiles += it }
        }

    private suspend fun TurnCoordinator.runIncoming(
        conversationId: ChatConversationId,
        message: IncomingMessage,
        chat: ChatPlatformAdapter,
    ) {
        val sessionId =
            ConversationId(conversationId.channelId, conversationId.threadId ?: message.id)
        run(
            TurnTrigger.Incoming(
                sessionId,
                events(conversationId, listOf(message)),
                chat,
            )
        )
    }
}
