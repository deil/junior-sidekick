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
import com.github.uncomplexco.sidekick.application.chat.ChatMessage
import com.github.uncomplexco.sidekick.application.chat.ChatMessageEvent
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.chat.ChatSourceScope
import com.github.uncomplexco.sidekick.application.chat.Inbox
import com.github.uncomplexco.sidekick.application.chat.IncomingChatFile
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageType
import com.github.uncomplexco.sidekick.application.chat.OutputChannel
import com.github.uncomplexco.sidekick.application.chat.PublishedMessage
import com.github.uncomplexco.sidekick.application.chat.TurnLifecycle
import com.github.uncomplexco.sidekick.application.context.ProjectContext
import com.github.uncomplexco.sidekick.application.context.ProjectContexts
import com.github.uncomplexco.sidekick.application.context.SessionContextCompactor
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.conversation.ConversationState
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.conversation.SessionManager
import com.github.uncomplexco.sidekick.application.conversation.SessionMessage
import com.github.uncomplexco.sidekick.application.conversation.SessionMessageRole
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.application.stats.AgentStats
import com.github.uncomplexco.sidekick.application.stats.AgentUsageStats
import com.github.uncomplexco.sidekick.ports.InboxItem
import com.github.uncomplexco.sidekick.testing.StubChatAdapter
import com.github.uncomplexco.sidekick.testing.StubSkillsCatalog
import com.github.uncomplexco.sidekick.testing.StubTurnFactory
import com.github.uncomplexco.sidekick.testing.enqueue
import com.github.uncomplexco.sidekick.testing.testInbox
import com.github.uncomplexco.sidekick.testing.virtualPathsFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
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
    private fun events(id: ChatConversationId, messages: List<IncomingMessage>) =
        messages.mapIndexed { index, message ->
            InboxItem(
                index + 1L,
                ChatMessageEvent.INBOX_TYPE,
                Instant.EPOCH,
                Json.encodeToJsonElement(ChatMessageEvent(id.channelId, id.threadId, message)),
            )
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
            Files.writeString(projectInstructionsFile(config, conversation), markdown)
            val replies = mutableListOf<String>()
            val lifecycle = mutableListOf<String>()
            val ingested = mutableListOf<List<IncomingChatFile>>()
            val executed = mutableListOf<TurnContext>()
            val chat = chat(replies, lifecycle, ingestedFiles = ingested)
            val coordinator =
                TurnCoordinator(
                    sessions,
                    participation(config),
                    AgentTurnExecutor { context, _, _, _ ->
                        executed += context
                        successfulResult()
                    },
                    StubSkillsCatalog(),
                    chat.turnFactory,
                )

            // Act
            coordinator.runIncoming(
                conversation,
                events(ChatConversationId("C123", "thread"), listOf(incoming(1))),
                chat.adapter.platform,
            )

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
            val file = projectInstructionsFile(config, conversation)
            Files.writeString(file, "---\ntags: engineering\n---\nInstructions")
            val replies = mutableListOf<String>()
            val executed = mutableListOf<TurnContext>()
            val chat = chat(replies, mutableListOf())
            val coordinator =
                TurnCoordinator(
                    sessions,
                    participation(config),
                    AgentTurnExecutor { context, _, _, _ ->
                        executed += context
                        successfulResult()
                    },
                    StubSkillsCatalog(),
                    chat.turnFactory,
                )
            coordinator.runIncoming(
                conversation,
                events(ChatConversationId("C123", "thread"), listOf(incoming(1))),
                chat.adapter.platform,
            )
            Files.writeString(
                file,
                "---\ntags: [engineering, productA]\n---\nCorrected instructions",
            )

            coordinator.runIncoming(
                conversation,
                events(ChatConversationId("C123", "thread"), listOf(incoming(1))),
                chat.adapter.platform,
            )

            assertEquals(
                ProjectContext(setOf("engineering", "productA"), "Corrected instructions"),
                executed.single().conversation.project,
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
                            chat.turnFactory,
                        )
                    val conversation = ConversationId("C123", "thread")
                    val inbox =
                        testInbox(
                            SidekickCoroutineScope(this),
                            coordinator,
                            chat.adapter,
                            conversation,
                        )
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
        fun `stop is still visible after an empty steering drain`() = runBlocking {
            withTimeout(5_000) {
                // Arrange
                val config = config()
                val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
                val replies = mutableListOf<String>()
                val started = CompletableDeferred<Unit>()
                val takeSteering = CompletableDeferred<Unit>()
                val consumed = CompletableDeferred<List<SessionMessage>>()
                val drain = CompletableDeferred<Unit>()
                val checkpoint = CompletableDeferred<Pair<List<SessionMessage>, Boolean>>()
                val chat = chat(replies, mutableListOf())
                val coordinator =
                    TurnCoordinator(
                        conversationManager(config, store),
                        participation(config),
                        AgentTurnExecutor { _, _, _, steer ->
                            started.complete(Unit)
                            takeSteering.await()
                            consumed.complete(steer.drain())
                            drain.await()
                            checkpoint.complete(steer.drain() to steer.stopRequested())
                            TurnExecutionResult.Stopped(
                                AgentStats(
                                    "normal",
                                    AgentUsageStats(inputTokenCount = 11, outputTokenCount = 7),
                                )
                            )
                        },
                        StubSkillsCatalog(),
                        chat.turnFactory,
                    )
                val conversation = ConversationId("C123", "thread")
                val inbox =
                    testInbox(
                        SidekickCoroutineScope(this),
                        coordinator,
                        chat.adapter,
                        conversation,
                    )
                assertTrue(inbox.enqueue(conversation, incoming(1)))
                started.await()
                assertTrue(inbox.enqueue(conversation, incoming(2)))
                takeSteering.complete(Unit)
                val steered = consumed.await()
                assertTrue(inbox.enqueue(conversation, incoming(3)))

                // Act
                inbox.requestStop(conversation.lockKey())
                drain.complete(Unit)
                coroutineContext.job.children.toList().joinAll()

                // Assert
                assertEquals(listOf("m2"), steered.map { it.id })
                assertEquals(emptyList<SessionMessage>() to true, checkpoint.await())
                assertEquals(listOf("🫡 Stop received. Tools down."), replies)
                val saved = store.load(conversation)
                assertStoppedMessages(saved.messages, listOf("m1", "m2"))
                assertEquals(11L, saved.stats.consumedInputTokens)
                assertEquals(7L, saved.stats.consumedOutputTokens)
            }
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
                    val chat = chat(replies, mutableListOf())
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
                            chat.turnFactory,
                        )
                    val conversation = ConversationId("C123", "thread")
                    val inbox =
                        testInbox(
                            SidekickCoroutineScope(this),
                            coordinator,
                            chat.adapter,
                            conversation,
                        )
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

    private fun assertStoppedMessages(
        messages: List<SessionMessage>,
        expectedInputIds: List<String> = listOf("m1"),
    ) {
        val inputs = messages.filter { it.role == SessionMessageRole.USER }
        assertEquals(expectedInputIds, inputs.map { it.id })
        assertTrue(inputs.all { it.replied == false && it.skippedReason == "USER_STOPPED" })
        val reply = messages.single { it.role == SessionMessageRole.ASSISTANT }
        assertEquals("🫡 Stop received. Tools down.", reply.text)
    }

    @Nested
    inner class InvalidInboxItems {
        private val conversation = ConversationId("C123", "thread")
        private val agentConfig by lazy { config() }
        private val store by lazy {
            FilesystemConversationStateStore(agentConfig, ChatPlatform.SLACK)
        }
        private val chat = StubChatAdapter()
        private val started = CompletableDeferred<Unit>()
        private val checkpoint = CompletableDeferred<Unit>()
        private val updates = mutableListOf<List<SessionMessage>>()
        private val firstValid = ChatMessageEvent("C123", "thread", incoming(3))
        private val secondValid = ChatMessageEvent("C123", "thread", incoming(2))
        private val unsupported =
            InboxItem(
                1,
                "test:Unsupported",
                Instant.EPOCH,
                Json.encodeToJsonElement(ChatMessageEvent("C999", "discarded", incoming(9))),
            )
        private val malformed =
            InboxItem(
                3,
                ChatMessageEvent.INBOX_TYPE,
                Instant.EPOCH,
                Json.parseToJsonElement("""{"channelId":"C999","threadId":"discarded"}"""),
            )

        @Test
        fun `initial batch skips invalid items and replies through the first valid event`() =
            runBlocking {
                // Arrange
                val inputs = mutableListOf<List<String>>()
                val coordinator = coordinator { _, input, _, _ ->
                    inputs += input.map { it.id }
                    successfulResult()
                }
                val items = mixedBatch()

                // Act
                coordinator.runIncoming(conversation, items, chat.platform)

                // Assert
                assertEquals(listOf(listOf("m3", "m2")), inputs)
                assertEquals(listOf(firstValid), chat.openedEvents)
                assertCompleted(listOf("m2", "m3"))
            }

        @Test
        fun `initial batch with only invalid items does not start a turn`() = runBlocking {
            // Arrange
            val executed = mutableListOf<TurnContext>()
            val coordinator = coordinator { context, _, _, _ ->
                executed += context
                successfulResult()
            }
            val items = listOf(unsupported, malformed)

            // Act
            coordinator.runIncoming(conversation, items, chat.platform)

            // Assert
            assertTrue(executed.isEmpty())
            assertTrue(chat.openedEvents.isEmpty())
            assertTrue(chat.replies.isEmpty())
            assertFalse(store.exists(conversation))
        }

        @Test
        fun `steering skips invalid items and completes valid siblings in enqueue order`() =
            runBlocking {
                withTimeout(5_000) {
                    // Arrange
                    val items = mixedBatch()
                    val inbox = startTurn()

                    // Act
                    steer(inbox, items)

                    // Assert
                    assertEquals(listOf("m3", "m2"), updates.single().map { it.id })
                    assertEquals(
                        listOf("m1", "m3", "m2"),
                        chat.completedEvents.map { it.message.id },
                    )
                    assertCompleted(listOf("m1", "m2", "m3"))
                }
            }

        @Test
        fun `steering with only invalid items returns no messages and the active turn completes`() =
            runBlocking {
                withTimeout(5_000) {
                    // Arrange
                    val items = listOf(unsupported, malformed)
                    val inbox = startTurn()

                    // Act
                    steer(inbox, items)

                    // Assert
                    assertTrue(updates.single().isEmpty())
                    assertEquals(listOf("m1"), chat.completedEvents.map { it.message.id })
                    assertCompleted(listOf("m1"))
                }
            }

        private fun mixedBatch() =
            listOf(
                unsupported,
                InboxItem(
                    2,
                    ChatMessageEvent.INBOX_TYPE,
                    Instant.EPOCH,
                    Json.encodeToJsonElement(firstValid),
                ),
                malformed,
                InboxItem(
                    4,
                    ChatMessageEvent.INBOX_TYPE,
                    Instant.EPOCH,
                    Json.encodeToJsonElement(secondValid),
                ),
            )

        private fun coordinator(agent: AgentTurnExecutor) =
            TurnCoordinator(
                conversationManager(agentConfig, store),
                participation(agentConfig),
                agent,
                StubSkillsCatalog(),
                chat.turnFactory,
            )

        private suspend fun CoroutineScope.startTurn(): Inbox {
            val coordinator = coordinator { _, _, _, steering ->
                started.complete(Unit)
                checkpoint.await()
                updates += steering.drain()
                successfulResult()
            }
            val inbox = testInbox(SidekickCoroutineScope(this), coordinator, chat, conversation)
            assertTrue(inbox.enqueue(conversation, incoming(1)))
            started.await()
            return inbox
        }

        private suspend fun CoroutineScope.steer(inbox: Inbox, items: List<InboxItem>) {
            items.forEach { assertTrue(inbox.enqueue(conversation.lockKey(), it.type, it.payload)) }
            checkpoint.complete(Unit)
            coroutineContext.job.children.toList().joinAll()
        }

        private fun assertCompleted(expectedIds: List<String>) {
            val saved = store.load(conversation).messages
            val inputs = saved.filter { it.role == SessionMessageRole.USER }
            assertEquals(expectedIds, inputs.map { it.id })
            assertTrue(inputs.all { it.replied == true && it.skippedReason == null })
            assertEquals("done", saved.single { it.role == SessionMessageRole.ASSISTANT }.text)
            assertEquals(listOf("done"), chat.replies)
        }
    }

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
                val recorded = CompletableDeferred<Pair<List<SessionMessage>, ChatSourceScope?>>()
                val chat = StubChatAdapter()
                val coordinator =
                    TurnCoordinator(
                        conversationManager(config, store),
                        participation(config),
                        AgentTurnExecutor { context, _, _, steering ->
                            started.complete(Unit)
                            drain.await()
                            recorded.complete(steering.drain() to context.chatSource)
                            successfulResult()
                        },
                        StubSkillsCatalog(),
                        chat.turnFactory,
                    )
                val dm = ChatConversationId("D123")
                val session = ConversationId("D123", "m1")
                val thread = ChatConversationId("C456", "routed-thread")
                val trigger = IncomingMessageType.ASSISTANT_MESSAGE
                val first = incoming(1).copy(type = trigger)
                val third = incoming(3).copy(type = trigger)
                val second = incoming(2).copy(type = trigger)
                val inbox = testInbox(SidekickCoroutineScope(this), coordinator, chat, session)
                assertTrue(inbox.enqueue(session, first, dm))
                started.await()

                // Act
                assertTrue(inbox.enqueue(session, third, thread))
                assertTrue(inbox.enqueue(session, second, thread))
                drain.complete(Unit)
                coroutineContext.job.children.toList().joinAll()

                // Assert
                val (steered, source) = recorded.await()
                assertEquals(listOf("m3", "m2"), steered.map { it.id })
                assertEquals(ChatSourceScope("D123"), source)
                assertEquals(listOf("done"), chat.replies)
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
                assertEquals(
                    listOf("m1" to true, "m2" to true, "m3" to true),
                    store
                        .load(session)
                        .messages
                        .filter { it.role == SessionMessageRole.USER }
                        .map { it.id to it.replied },
                )
            }
        }

        @Test
        fun `a successful steered turn replies to consumed input and leaves later input for the next turn`() =
            runBlocking {
                val run = runSteeredTurns { successfulResult() }

                assertEquals(listOf("m1", "m2", "m3"), run.firstCompletedInputs.map { it.id })
                assertEquals(listOf(true, true, true), run.firstCompletedInputs.map { it.replied })
                assertEquals(
                    listOf(null, null, null),
                    run.firstCompletedInputs.map { it.skippedReason },
                )
                assertEquals(listOf("done", "next reply"), run.replies)
                assertEquals(
                    listOf(
                        "m1" to "processing",
                        "m2" to "processing",
                        "m3" to "processing",
                        "m1" to "completed",
                        "m2" to "completed",
                        "m3" to "completed",
                        "m4" to "processing",
                        "m4" to "completed",
                    ),
                    run.lifecycle,
                )
                assertEquals(
                    listOf("done", "next reply"),
                    run.saved.messages
                        .filter { it.role == SessionMessageRole.ASSISTANT }
                        .map { it.text },
                )
                assertEquals(22L, run.saved.stats.consumedInputTokens)
                assertEquals(14L, run.saved.stats.consumedOutputTokens)
            }

        @Test
        fun `a failed steered turn skips consumed input and leaves later input for the next turn`() =
            runBlocking {
                val run = runSteeredTurns { error("model failed after steering") }

                assertEquals(listOf("m1", "m2", "m3"), run.firstCompletedInputs.map { it.id })
                assertEquals(
                    listOf(false, false, false),
                    run.firstCompletedInputs.map { it.replied },
                )
                assertEquals(
                    listOf("AGENT_FAILURE", "AGENT_FAILURE", "AGENT_FAILURE"),
                    run.firstCompletedInputs.map { it.skippedReason },
                )
                assertEquals(
                    listOf(":warning: model failed after steering", "next reply"),
                    run.replies,
                )
                assertEquals(
                    listOf(
                        "m1" to "processing",
                        "m2" to "processing",
                        "m3" to "processing",
                        "m1" to "failed",
                        "m2" to "failed",
                        "m3" to "failed",
                        "m4" to "processing",
                        "m4" to "completed",
                    ),
                    run.lifecycle,
                )
                assertEquals(
                    listOf("next reply"),
                    run.saved.messages
                        .filter { it.role == SessionMessageRole.ASSISTANT }
                        .map { it.text },
                )
                assertEquals(11L, run.saved.stats.consumedInputTokens)
                assertEquals(7L, run.saved.stats.consumedOutputTokens)
            }

        private suspend fun runSteeredTurns(firstResult: () -> TurnExecutionResult): SteeredRun =
            withTimeout(10_000) {
                val config = config()
                val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
                val started = CompletableDeferred<Unit>()
                val updated = CompletableDeferred<List<SessionMessage>>()
                val followUp = CompletableDeferred<List<SessionMessage>>()
                val drain = CompletableDeferred<Unit>()
                val finish = CompletableDeferred<Unit>()
                val finishFollowUp = CompletableDeferred<Unit>()
                val replies = mutableListOf<String>()
                val lifecycle = mutableListOf<Pair<String, String>>()
                val llm = mock(LlmParticipationClassifier::class.java)
                val executions = ArrayDeque<AgentTurnExecutor>()
                executions += AgentTurnExecutor { _, _, _, steer ->
                    started.complete(Unit)
                    drain.await()
                    updated.complete(steer.drain())
                    finish.await()
                    firstResult()
                }
                executions += AgentTurnExecutor { _, input, _, _ ->
                    followUp.complete(input)
                    finishFollowUp.await()
                    successfulResult("next reply")
                }
                val chat = chat(replies, mutableListOf(), messageLifecycle = lifecycle)
                val coordinator =
                    TurnCoordinator(
                        conversationManager(config, store),
                        TurnParticipation(config, DeterministicParticipationClassifier(), llm),
                        AgentTurnExecutor { context, input, output, inbox ->
                            executions.removeFirst().execute(context, input, output, inbox)
                        },
                        StubSkillsCatalog(reviewSkills()),
                        chat.turnFactory,
                    )
                val sessionId = ConversationId("C123", "thread")
                val inbox =
                    testInbox(SidekickCoroutineScope(this), coordinator, chat.adapter, sessionId)
                assertTrue(inbox.enqueue(sessionId, incoming(1)))
                started.await()

                // Act
                steeringMessages().forEach { assertTrue(inbox.enqueue(sessionId, it)) }
                drain.complete(Unit)
                val steered = updated.await()
                val duringSteering = store.load(sessionId).messages.replyOutcomes()
                assertTrue(inbox.enqueue(sessionId, incoming(4)))
                finish.complete(Unit)
                val next = followUp.await()
                val beforeFollowUp = store.load(sessionId).userMessages()
                finishFollowUp.complete(Unit)
                coroutineContext.job.children.toList().joinAll()

                // Assert
                assertSteeredInput(steered, duringSteering)
                val saved = store.load(sessionId)
                assertFollowUpOutcomes(next, beforeFollowUp, saved.userMessages())
                verifyNoInteractions(llm)
                SteeredRun(beforeFollowUp.dropLast(1), replies, lifecycle, saved)
            }

        private fun assertFollowUpOutcomes(
            next: List<SessionMessage>,
            beforeFollowUp: List<SessionMessage>,
            afterFollowUp: List<SessionMessage>,
        ) {
            assertEquals(listOf("m4"), next.map { it.id })
            val pending = beforeFollowUp.last()
            assertEquals("m4" to null, pending.id to pending.replied)
            assertEquals(
                beforeFollowUp.dropLast(1).map { Triple(it.id, it.replied, it.skippedReason) },
                afterFollowUp.dropLast(1).map { Triple(it.id, it.replied, it.skippedReason) },
            )
            val completed = afterFollowUp.last()
            assertEquals("m4" to true, completed.id to completed.replied)
            assertNull(completed.skippedReason)
        }

        @Test
        fun `delivery failure reaches Inbox and removes processing reactions from all consumed inputs`() =
            steeringTest {
                // Arrange
                val config = config()
                val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
                val started = CompletableDeferred<Unit>()
                val drain = CompletableDeferred<Unit>()
                val deliveryFailure = IllegalStateException("delivery failed")
                val handlerFailures = mutableListOf<Exception>()
                val events = mutableListOf<Pair<String, String>>()
                val chat =
                    chat(
                        mutableListOf(),
                        mutableListOf(),
                        messageLifecycle = events,
                        onDeliver = { throw deliveryFailure },
                    )
                val coordinator =
                    TurnCoordinator(
                        conversationManager(config, store),
                        participation(config),
                        AgentTurnExecutor { _, _, _, steer ->
                            started.complete(Unit)
                            drain.await()
                            steer.drain()
                            successfulResult()
                        },
                        StubSkillsCatalog(),
                        chat.turnFactory,
                    )
                val conversation = ConversationId("C123", "thread")
                val inbox =
                    testInbox(
                        SidekickCoroutineScope(this),
                        coordinator,
                        chat.adapter,
                        conversation,
                    ) { id, items, adapter, inbox ->
                        try {
                            coordinator.runIncoming(id, items, adapter.platform, inbox)
                        } catch (error: Exception) {
                            handlerFailures += error
                            throw error
                        }
                    }
                assertTrue(inbox.enqueue(conversation, incoming(1)))
                started.await()

                // Act
                assertTrue(inbox.enqueue(conversation, incoming(2)))
                drain.complete(Unit)
                coroutineContext.job.children.toList().joinAll()

                // Assert
                assertSame(deliveryFailure, handlerFailures.single())
                assertFailedDeliveryOutcomes(events, store.load(conversation))
            }

        private fun assertFailedDeliveryOutcomes(
            events: List<Pair<String, String>>,
            saved: ConversationState,
        ) {
            assertEquals(
                listOf(
                    "m1" to "processing",
                    "m2" to "processing",
                    "m1" to "failed",
                    "m2" to "failed",
                ),
                events,
            )
            assertEquals(listOf("m1" to null, "m2" to null), saved.messages.replyOutcomes())
        }

        @Test
        fun `successive drains return new input and refresh the executor's live context`() =
            steeringTest {
                // Arrange
                val config = config()
                val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
                val conversation = ConversationId("C123", "thread")
                val projectFile = projectInstructionsFile(config, conversation)
                Files.writeString(projectFile, "---\ntags: [engineering]\n---\nUse staging.")
                val first = incoming(3)
                val sameTimestamp =
                    incoming(2)
                        .copy(
                            createdAtMs = first.createdAtMs,
                            files = listOf(reportFile("report", "/data/report.txt")),
                        )
                val drains = Channel<Unit>()
                val checkpoints = Channel<SteeringCheckpoint>()
                val chat = StubChatAdapter()
                val coordinator =
                    TurnCoordinator(
                        conversationManager(config, store),
                        participation(config),
                        checkpointAgent(drains, checkpoints),
                        StubSkillsCatalog(),
                        chat.turnFactory,
                    )
                val inbox = testInbox(SidekickCoroutineScope(this), coordinator, chat, conversation)
                assertTrue(inbox.enqueue(conversation, first))
                val initial = checkpoints.receive()
                Files.writeString(projectFile, "---\ntags: [production]\n---\nUse production.")
                val admissions = mutableListOf<Boolean>()

                suspend fun steer(vararg messages: IncomingMessage): SteeringCheckpoint {
                    messages.forEach { admissions += inbox.enqueue(conversation, it) }
                    drains.send(Unit)
                    return checkpoints.receive()
                }

                // Act
                val tied = steer(sameTimestamp)
                val older = steer(incoming(1))
                val duplicates = steer(sameTimestamp, first)
                drains.close()
                coroutineContext.job.children.toList().joinAll()

                // Assert
                assertEquals(listOf(true, true, true, true), admissions)
                assertSteeringCheckpoints(initial, tied, older, duplicates)
                assertEquals(listOf("done"), chat.replies)
                assertEquals(
                    listOf("m1" to true, "m2" to true, "m3" to true),
                    store.load(conversation).userMessages().sortedBy { it.id }.replyOutcomes(),
                )
            }

        private fun checkpointAgent(
            drains: Channel<Unit>,
            checkpoints: Channel<SteeringCheckpoint>,
        ) = AgentTurnExecutor { context, input, _, inbox ->
            fun observe(drained: List<SessionMessage>) =
                SteeringCheckpoint(
                    drained.map { it.id },
                    context.lastMessageId,
                    context.sessionFiles.map { it.id },
                    input.toList(),
                    context.conversation.project,
                )

            checkpoints.send(observe(emptyList()))
            while (drains.receiveCatching().isSuccess) {
                checkpoints.send(observe(inbox.drain()))
            }
            successfulResult()
        }

        private fun assertSteeringCheckpoints(
            initial: SteeringCheckpoint,
            tied: SteeringCheckpoint,
            older: SteeringCheckpoint,
            duplicates: SteeringCheckpoint,
        ) {
            assertEquals(listOf("m3"), initial.input.map { it.id })
            val project = ProjectContext(setOf("engineering"), "Use staging.")
            val before = SteeringCheckpoint(emptyList(), "m3", emptyList(), initial.input, project)
            val afterTie =
                SteeringCheckpoint(listOf("m2"), "m2", listOf("report"), initial.input, project)
            assertEquals(before, initial)
            assertEquals(afterTie, tied)
            assertEquals(afterTie.copy(drainedIds = listOf("m1")), older)
            assertEquals(afterTie.copy(drainedIds = emptyList()), duplicates)
        }

        private fun steeringTest(test: suspend CoroutineScope.() -> Unit) = runBlocking {
            withTimeout(5_000, test)
        }
    }

    private data class SteeringCheckpoint(
        val drainedIds: List<String>,
        val reactionTarget: String,
        val attachmentIds: List<String>,
        val input: List<SessionMessage>,
        val project: ProjectContext,
    )

    private data class SteeredRun(
        val firstCompletedInputs: List<SessionMessage>,
        val replies: List<String>,
        val lifecycle: List<Pair<String, String>>,
        val saved: ConversationState,
    )

    private fun ConversationState.userMessages() = messages.filter {
        it.role == SessionMessageRole.USER
    }

    private fun List<SessionMessage>.replyOutcomes() = map { it.id to it.replied }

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
        listOf(
            steeringMessage(2, "/review What about latency?", "U123"),
            steeringMessage(3, "/review Actually, staging", "bob"),
        )

    private fun steeringMessage(index: Int, text: String, username: String) =
        incoming(index, text, IncomingMessageType.PASSIVE_MESSAGE)
            .copy(
                sender = MessageAuthor(username, "User"),
                files =
                    (1..6).map { number ->
                        reportFile("f$index-$number", "/data/$index-$number.txt")
                    },
            )

    private fun reportFile(id: String, path: String) =
        IncomingChatFile(
            id,
            "report.txt",
            "text/plain",
            "txt",
            "https://files/report",
            "https://chat/report",
            path,
        )

    private fun projectInstructionsFile(config: AgentConfig, conversation: ConversationId) =
        virtualPathsFactory(config, ChatPlatform.SLACK)
            .forConversation(conversation)
            .projectRoot
            .resolve("AGENTS.md")

    private fun assertSteeredInput(
        steered: List<SessionMessage>,
        savedOutcomes: List<Pair<String, Boolean?>>,
    ) {
        assertEquals(listOf("m2", "m3"), steered.map { it.id })
        assertEquals(
            listOf("review", "review"),
            steered.map { it.explicitSkillInvocation?.skillName },
        )
        assertEquals(listOf(5, 5), steered.map { it.fileIds.size })
        assertEquals("bob", steered.last().author?.username)
        assertEquals(listOf("m1" to null, "m2" to null, "m3" to null), savedOutcomes)
    }

    @Nested
    inner class BatchLifecycle {
        @Test
        fun `a reply completes every input in the batch`() = runBlocking {
            val run = runBatch { _, _, _, _ -> successfulResult() }

            assertEquals(listOf("done"), run.replies)
            assertEquals(
                listOf(
                    "m1" to "processing",
                    "m2" to "processing",
                    "m1" to "completed",
                    "m2" to "completed",
                ),
                run.lifecycle,
            )
            assertEquals(listOf("m1" to true, "m2" to true), run.inputs.map { it.id to it.replied })
        }

        @Test
        fun `an agent failure clears reactions and skips every input in the batch`() = runBlocking {
            val run = runBatch { _, _, _, _ -> error("model unavailable") }

            assertEquals(listOf(":warning: model unavailable"), run.replies)
            assertEquals(
                listOf(
                    "m1" to "processing",
                    "m2" to "processing",
                    "m1" to "failed",
                    "m2" to "failed",
                ),
                run.lifecycle,
            )
            assertEquals(
                listOf("m1" to false, "m2" to false),
                run.inputs.map { it.id to it.replied },
            )
            assertEquals(
                listOf("AGENT_FAILURE", "AGENT_FAILURE"),
                run.inputs.map { it.skippedReason },
            )
        }

        private suspend fun runBatch(agent: AgentTurnExecutor): BatchRun {
            val config = config()
            val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
            val sessions = conversationManager(config, store)
            val conversation = ConversationId("C123", "thread")
            val lifecycle = mutableListOf<Pair<String, String>>()
            val replies = mutableListOf<String>()
            val seen = mutableListOf<List<String>>()
            val chat = chat(replies, mutableListOf(), messageLifecycle = lifecycle)
            val coordinator =
                TurnCoordinator(
                    sessions,
                    participation(config),
                    AgentTurnExecutor { context, input, output, inbox ->
                        seen += input.map { it.id }
                        agent.execute(context, input, output, inbox)
                    },
                    StubSkillsCatalog(),
                    chat.turnFactory,
                )

            coordinator.runIncoming(
                conversation,
                events(ChatConversationId("C123", "thread"), listOf(incoming(1), incoming(2))),
                chat.adapter.platform,
            )

            assertEquals(listOf(listOf("m1", "m2")), seen)
            return BatchRun(
                replies,
                lifecycle,
                store.load(conversation).messages.filter { it.role == SessionMessageRole.USER },
            )
        }
    }

    private data class BatchRun(
        val replies: List<String>,
        val lifecycle: List<Pair<String, String>>,
        val inputs: List<SessionMessage>,
    )

    @Nested
    inner class BatchOutcomes {
        @Test
        fun `file limit applies per message while one agent execution receives both sets of attachments`() =
            runBlocking {
                // Arrange
                val config = config()
                val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
                val sessions = conversationManager(config, store)
                val observed = mutableListOf<Pair<TurnContext, List<SessionMessage>>>()
                val chat = StubChatAdapter()
                val coordinator =
                    TurnCoordinator(
                        sessions,
                        participation(config),
                        AgentTurnExecutor { context, input, _, _ ->
                            observed += context to input
                            successfulResult()
                        },
                        StubSkillsCatalog(),
                        chat.turnFactory,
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
                coordinator.runIncoming(
                    ConversationId("C123", "thread"),
                    events(ChatConversationId("C123", "thread"), messages),
                    chat.platform,
                )

                // Assert
                val (context, input) = observed.single()
                assertEquals(listOf("m1", "m2"), input.map { it.id })
                assertEquals((1..5).map { "f1-$it" }, input[0].fileIds)
                assertEquals((1..5).map { "f2-$it" }, input[1].fileIds)
                assertEquals(10, context.sessionFiles.size)
                assertEquals("m2", context.lastMessageId)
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
                val chat = chat(replies, events)
                val coordinator =
                    TurnCoordinator(
                        sessions,
                        participation(config),
                        AgentTurnExecutor { _, _, _, _ -> error("Skipped batch must not execute") },
                        StubSkillsCatalog(),
                        chat.turnFactory,
                    )

                // Act
                coordinator.runIncoming(
                    conversation,
                    events(
                        ChatConversationId("C123", "thread"),
                        listOf(
                            incoming(1, "thanks", IncomingMessageType.PASSIVE_MESSAGE),
                            incoming(2, "got it", IncomingMessageType.PASSIVE_MESSAGE),
                        ),
                    ),
                    chat.adapter.platform,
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
    inner class InboxBatching {
        @Test
        fun `blocked conversation does not prevent another conversation from completing`() =
            runBlocking {
                withTimeout(10_000) {
                    // Arrange
                    val config = config()
                    val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
                    val sessions = conversationManager(config, store)
                    val blocked = ConversationId("C123", "blocked")
                    val other = ConversationId("C123", "other")
                    val started = Channel<ConversationId>(Channel.UNLIMITED)
                    val release = CompletableDeferred<Unit>()
                    val otherCompleted = CompletableDeferred<Unit>()
                    val blockedCompleted = CompletableDeferred<Unit>()
                    val ready = mapOf(blocked to release, other to CompletableDeferred(Unit))
                    val completion = mapOf("m1" to blockedCompleted, "m2" to otherCompleted)
                    val chat =
                        chat(
                            mutableListOf(),
                            mutableListOf(),
                            onCompleted = { completion.getValue(it.id).complete(Unit) },
                        )
                    val coordinator =
                        TurnCoordinator(
                            sessions,
                            participation(config),
                            AgentTurnExecutor { context, _, _, _ ->
                                val conversation = context.conversation.conversationId
                                started.send(conversation)
                                ready.getValue(conversation).await()
                                successfulResult()
                            },
                            StubSkillsCatalog(),
                            chat.turnFactory,
                        )
                    val inbox =
                        testInbox(
                            SidekickCoroutineScope(this),
                            coordinator,
                            chat.adapter,
                            blocked,
                            other,
                        )

                    // Act
                    assertTrue(inbox.enqueue(blocked, incoming(1)))
                    val first = started.receive()
                    assertTrue(inbox.enqueue(other, incoming(2)))
                    val second = started.receive()
                    otherCompleted.await()
                    val otherInput = store.load(other).messages.single { it.id == "m2" }
                    val blockedInput = store.load(blocked).messages.single()
                    release.complete(Unit)
                    blockedCompleted.await()

                    // Assert
                    assertEquals(listOf(blocked, other), listOf(first, second))
                    assertEquals(true, otherInput.replied)
                    assertEquals("m1", blockedInput.id)
                    assertNull(blockedInput.replied)
                    assertEquals(
                        true,
                        store.load(blocked).messages.single { it.id == "m1" }.replied,
                    )
                }
            }

        @Test
        fun `queued messages form one next turn and messages arriving during it wait for the following turn`() =
            runBlocking {
                withTimeout(10_000) {
                    // Arrange
                    val config = config()
                    val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
                    val observed = Channel<List<String>>(Channel.UNLIMITED)
                    val proceed = Channel<Unit>(Channel.UNLIMITED)
                    val replies = mutableListOf<String>()
                    val chat = chat(replies, mutableListOf())
                    val coordinator =
                        TurnCoordinator(
                            conversationManager(config, store),
                            participation(config),
                            AgentTurnExecutor { _, input, _, _ ->
                                observed.send(input.map { it.id })
                                proceed.receive()
                                successfulResult()
                            },
                            StubSkillsCatalog(),
                            chat.turnFactory,
                        )
                    val sessionId = ConversationId("C123", "thread")
                    val inbox =
                        testInbox(
                            SidekickCoroutineScope(this),
                            coordinator,
                            chat.adapter,
                            sessionId,
                        )
                    assertTrue(inbox.enqueue(sessionId, incoming(1)))
                    val first = observed.receive()

                    // Act
                    assertTrue(inbox.enqueue(sessionId, incoming(2)))
                    assertTrue(inbox.enqueue(sessionId, incoming(3)))
                    proceed.send(Unit)
                    val second = observed.receive()
                    val duringSecond = store.load(sessionId).userMessages().replyOutcomes()
                    assertTrue(inbox.enqueue(sessionId, incoming(4)))
                    proceed.send(Unit)
                    val third = observed.receive()
                    val duringThird = store.load(sessionId).userMessages().replyOutcomes()
                    proceed.send(Unit)
                    coroutineContext.job.children.toList().joinAll()

                    // Assert
                    assertEquals(
                        listOf(listOf("m1"), listOf("m2", "m3"), listOf("m4")),
                        listOf(first, second, third),
                    )
                    assertEquals(listOf("m1" to true, "m2" to null, "m3" to null), duringSecond)
                    assertEquals(
                        listOf("m1" to true, "m2" to true, "m3" to true, "m4" to null),
                        duringThird,
                    )
                    assertEquals(listOf("done", "done", "done"), replies)
                    assertCompletedBatches(store.load(sessionId))
                }
            }

        private fun assertCompletedBatches(saved: ConversationState) {
            assertEquals(3, saved.messages.count { it.role == SessionMessageRole.ASSISTANT })
            assertEquals(
                listOf("m1" to true, "m2" to true, "m3" to true, "m4" to true),
                saved.userMessages().replyOutcomes(),
            )
            assertEquals(33L, saved.stats.consumedInputTokens)
            assertEquals(21L, saved.stats.consumedOutputTokens)
        }
    }

    private fun incoming(
        index: Int,
        text: String = "help",
        type: IncomingMessageType = IncomingMessageType.EXPLICIT_MENTION,
    ) = IncomingMessage("m$index", index.toLong(), MessageAuthor("U123", "User"), text, type)

    private fun successfulResult(text: String = "done") =
        TurnExecutionResult.Completed(
            AgentResponse(text),
            AgentStats("normal", AgentUsageStats(inputTokenCount = 11, outputTokenCount = 7)),
        )

    @Test
    fun `posts temporary failure reply and marks message skipped when agent fails`() = runBlocking {
        // Arrange
        val config = config()
        val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
        val manager = conversationManager(config, store)
        val replies = mutableListOf<String>()
        val lifecycle = mutableListOf<String>()
        val metadata = mutableListOf<ResponseMetadata>()
        val conversation = ConversationId("C123", "1700000000.000")
        val chat = chat(replies, lifecycle, deliveredMetadata = metadata)
        val executor =
            TurnCoordinator(
                sessions = manager,
                participation = participation(config),
                agent =
                    AgentTurnExecutor { _, _, _, _ ->
                        error("OpenRouter API error: 429 Too Many Requests")
                    },
                skills = StubSkillsCatalog(),
                turnFactory = chat.turnFactory,
            )
        val message =
            IncomingMessage(
                id = "1700000000.000",
                createdAtMs = 1,
                sender = MessageAuthor(username = "U123", fullName = "User"),
                text = "<@USIDEKICK> help",
                type = IncomingMessageType.EXPLICIT_MENTION,
            )

        // Act
        executor.runIncoming(
            conversation,
            events(ChatConversationId("C123"), listOf(message)),
            chat.adapter.platform,
        )

        // Assert
        assertEquals(1, replies.size)
        assertEquals(":warning: OpenRouter API error: 429 Too Many Requests", replies.single())
        assertEquals(ResponseMetadata.RuntimeFailure, metadata.single())
        val state = store.load(conversation)
        val savedMessage = state.messages.single { it.id == message.id }
        assertEquals("AGENT_FAILURE", savedMessage.skippedReason)
        assertEquals(false, savedMessage.replied)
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
        val deliveredMetadata = mutableListOf<ResponseMetadata>()
        val lifecycle = mutableListOf<String>()
        val conversation = ConversationId("C123", "1700000000.000")
        val chat =
            chat(
                mutableListOf(),
                lifecycle,
                deliveredMetadata = deliveredMetadata,
                onDeliver = { delivered += it },
            )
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
                turnFactory = chat.turnFactory,
            )
        val message =
            IncomingMessage(
                id = "1700000000.000",
                createdAtMs = 1,
                sender = MessageAuthor(username = "U123", fullName = "User"),
                text = "<@USIDEKICK> send the report",
                type = IncomingMessageType.EXPLICIT_MENTION,
            )

        // Act
        executor.runIncoming(
            conversation,
            events(ChatConversationId("C123"), listOf(message)),
            chat.adapter.platform,
        )

        // Assert
        assertEquals(listOf(attachment), delivered.single().attachments)
        val deliveredStats = assertIs<ResponseMetadata.Turn>(deliveredMetadata.single()).stats
        assertEquals(1_200L, deliveredStats.inputTokenCount)
        assertEquals(345L, deliveredStats.outputTokenCount)
        assertFalse(Files.exists(stagedFile))
        val state = store.load(conversation)
        assertEquals(1_200L, state.stats.consumedInputTokens)
        assertEquals(345L, state.stats.consumedOutputTokens)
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
        val replies = mutableListOf<String>()
        val conversation = ConversationId("D123", "1700000000.000")
        val chat = chat(replies, lifecycle)
        val executor =
            TurnCoordinator(
                sessions = manager,
                participation = participation(config),
                agent = AgentTurnExecutor { _, _, _, _ -> error("agent should not run") },
                skills = StubSkillsCatalog(),
                turnFactory = chat.turnFactory,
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
            conversation,
            events(ChatConversationId("D123", "1700000000.000"), listOf(message)),
            chat.adapter.platform,
        )

        // Assert
        val saved = store.load(conversation).messages.single()
        assertEquals("1700000000.001", saved.id)
        assertEquals(false, saved.replied)
        assertEquals("ACKNOWLEDGMENT", saved.skippedReason)
        assertEquals(emptyList(), replies)
        assertEquals(emptyList(), lifecycle)
    }

    @Test
    fun `ends lifecycle even when begin throws`() = runBlocking {
        // Arrange
        val config = config()
        val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
        val manager = conversationManager(config, store)
        val events = mutableListOf<String>()
        val beginFailure = IllegalStateException("begin failed")
        val chat =
            chat(
                mutableListOf(),
                mutableListOf(),
                outputEvents = events,
                onBegin = {
                    events += "begin"
                    throw beginFailure
                },
            )
        val coordinator =
            TurnCoordinator(
                sessions = manager,
                participation = participation(config),
                agent = AgentTurnExecutor { _, _, _, _ -> error("agent should not run") },
                skills = StubSkillsCatalog(),
                turnFactory = chat.turnFactory,
            )

        // Act
        val failure =
            assertFailsWith<IllegalStateException> {
                coordinator.runIncoming(
                    ConversationId("C123", "thread"),
                    events(ChatConversationId("C123", "thread"), listOf(incoming(1))),
                    chat.adapter.platform,
                )
            }

        // Assert
        assertSame(beginFailure, failure)
        assertEquals(listOf("begin", "activity ended"), events)
    }

    @Test
    fun `thread batch seeds history when any message is an explicit mention`() = runBlocking {
        // Arrange
        val config = config()
        val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
        val manager = conversationManager(config, store)
        val chat =
            StubChatAdapter(
                history =
                    listOf(
                        ChatMessage(
                            "earlier",
                            SessionMessageRole.USER,
                            MessageAuthor("U123", "User"),
                            "Earlier request",
                            timestamp = 0,
                            files = emptyList(),
                        )
                    )
            )
        val coordinator =
            TurnCoordinator(
                sessions = manager,
                participation = participation(config),
                agent = AgentTurnExecutor { _, _, _, _ -> successfulResult() },
                skills = StubSkillsCatalog(),
                turnFactory = chat.turnFactory,
            )
        val conversation = ConversationId("C123", "thread")

        // Act
        coordinator.runIncoming(
            conversation,
            events(
                ChatConversationId("C123", "thread"),
                listOf(
                    incoming(1, "hello", IncomingMessageType.PASSIVE_MESSAGE),
                    incoming(2, "<@USIDEKICK> help", IncomingMessageType.EXPLICIT_MENTION),
                ),
            ),
            chat.platform,
        )

        // Assert
        assertEquals(listOf("done"), chat.replies)
        assertEquals(
            listOf("earlier" to null, "m1" to true, "m2" to true),
            store
                .load(conversation)
                .messages
                .filter { it.role == SessionMessageRole.USER }
                .map { it.id to it.replied },
        )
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
        deliveredMetadata: MutableList<ResponseMetadata> = mutableListOf(),
        messageLifecycle: MutableList<Pair<String, String>> = mutableListOf(),
        onCompleted: (IncomingMessage) -> Unit = {},
        outputEvents: MutableList<String> = mutableListOf(),
        ingestedFiles: MutableList<List<IncomingChatFile>> = mutableListOf(),
        onBegin: () -> Unit = {},
        onFailed: suspend () -> Unit = {},
        onDeliver: suspend (AgentResponse) -> Unit = {},
    ): TestChat {
        val adapter =
            object : ChatPlatformAdapter {
                override val platform = ChatPlatform.SLACK
                override val botUsername = "USIDEKICK"

                override suspend fun loadChannelDetails(channelId: String) =
                    ChatChannelDetails(ChannelVisibility.PRIVATE)

                override suspend fun ingestFiles(
                    conversationId: ConversationId,
                    files: List<IncomingChatFile>,
                ): List<IncomingChatFile> = files.also { ingestedFiles += it }
            }
        val output =
            object : TurnLifecycle, ResponseDelivery {
                override suspend fun begin() = onBegin()

                override fun progress(text: String?) = Unit

                override suspend fun end() {
                    outputEvents += "activity ended"
                }

                override suspend fun markProcessing(event: ChatMessageEvent) {
                    lifecycle += "processing"
                    messageLifecycle += event.message.id to "processing"
                }

                override suspend fun deliver(
                    response: AgentResponse,
                    metadata: ResponseMetadata,
                ): PublishedMessage {
                    onDeliver(response)
                    outputEvents += "notification: ${response.text}"
                    replies += response.text
                    deliveredMetadata += metadata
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
        return TestChat(adapter, OutputChannel(output, output, adapter))
    }

    private class TestChat(val adapter: ChatPlatformAdapter, output: OutputChannel) {
        val turnFactory = StubTurnFactory(output)
    }
}
