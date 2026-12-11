package com.github.uncomplexco.sidekick.application.turn

import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.ResponseMetaInfo
import com.github.uncomplexco.sidekick.adapters.files.FilesystemConversationStateStore
import com.github.uncomplexco.sidekick.adapters.files.LocalWorkspaceFilesystem
import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.agent.AgentTurnExecutor
import com.github.uncomplexco.sidekick.application.agent.KoogConfig
import com.github.uncomplexco.sidekick.application.agent.koog.ConversationStateChatHistoryProvider
import com.github.uncomplexco.sidekick.application.agent.koog.McpServersRegistry
import com.github.uncomplexco.sidekick.application.agent.koog.QueuedPromptExecutor
import com.github.uncomplexco.sidekick.application.agent.koog.SidekickAgent
import com.github.uncomplexco.sidekick.application.agent.openRouterExecutor
import com.github.uncomplexco.sidekick.application.agent.tools.AgentToolCatalog
import com.github.uncomplexco.sidekick.application.chat.ChatConversationId
import com.github.uncomplexco.sidekick.application.chat.ChatConversationKind
import com.github.uncomplexco.sidekick.application.chat.ChatMessage
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.IncomingBatch
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageType
import com.github.uncomplexco.sidekick.application.context.ProjectContexts
import com.github.uncomplexco.sidekick.application.context.SessionContextCompactor
import com.github.uncomplexco.sidekick.application.context.SystemPromptBuilder
import com.github.uncomplexco.sidekick.application.context.TurnPromptBuilder
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.conversation.SessionManager
import com.github.uncomplexco.sidekick.application.conversation.SessionMessageRole
import com.github.uncomplexco.sidekick.application.core.Projects
import com.github.uncomplexco.sidekick.application.core.Session
import com.github.uncomplexco.sidekick.application.turn.checkpoints.TurnCheckpointPersistence
import com.github.uncomplexco.sidekick.ports.ParticipationClassifier
import com.github.uncomplexco.sidekick.ports.filesystem.WorkspaceFilesystemFactory
import com.github.uncomplexco.sidekick.testing.StubChatAdapter
import com.github.uncomplexco.sidekick.testing.StubSkillsCatalog
import com.github.uncomplexco.sidekick.testing.TaskPersistenceFixture
import com.github.uncomplexco.sidekick.testing.sqliteProjectsRepository
import com.github.uncomplexco.sidekick.testing.usersService
import com.github.uncomplexco.sidekick.testing.virtualPathsFactory
import java.nio.file.Path
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import org.mockito.Mockito.atLeastOnce
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockStatic
import org.mockito.Mockito.spy
import org.mockito.Mockito.verify

class ChatSessionPersistenceTest {
    @TempDir lateinit var dir: Path

    private val author = MessageAuthor("alice", "Alice")
    private val thread = ConversationId("channel", "thread")

    @ParameterizedTest(name = "{0} first mid-thread mention")
    @EnumSource(ChatPlatform::class)
    fun `a mid-thread mention commits a session and seeds Koog with thread history`(
        platform: ChatPlatform
    ) = runBlocking {
        val fixture = Fixture(dir, platform)
        val chat = threadChat()
        val sessionsDuringModelCalls = mutableListOf<List<Session>>()
        val model =
            QueuedPromptExecutor(Message.Assistant("First answer", ResponseMetaInfo.Empty)) {
                sessionsDuringModelCalls += fixture.persistence.committedSessions()
            }
        val history = spy(ConversationStateChatHistoryProvider(fixture.store))
        val coordinator = fixture.koogCoordinator(model, history)
        val trigger = firstMention(platform, chat)

        withTimeout(10_000) { coordinator.run(trigger) }

        val session = fixture.persistence.committedSessions().single()
        assertEquals("channel:thread", session.uid)
        assertEquals(assertNotNull(fixture.projects.getByUid("channel").id), session.projectId)
        assertEquals(listOf(session), sessionsDuringModelCalls.single())
        verify(history, atLeastOnce()).load(session.uid)
        assertEquals(listOf("First answer"), chat.replies)
        assertEquals(listOf(thread), chat.historyRequests)
        assertEquals(listOf("root", "mention"), fixture.userMessageIds(thread))
        assertContains(
            model.prompts.single().messages.filterIsInstance<Message.User>().first().textContent(),
            "Earlier thread context",
        )
    }

    @ParameterizedTest(name = "{0} passive follow-up in an admitted thread")
    @EnumSource(ChatPlatform::class)
    fun `a passive follow-up reuses the committed row and continues Koog history`(
        platform: ChatPlatform
    ) = runBlocking {
        val fixture = Fixture(dir, platform)
        val chat = threadChat()
        val sessionsDuringModelCalls = mutableListOf<List<Session>>()
        val model =
            QueuedPromptExecutor(
                Message.Assistant("First answer", ResponseMetaInfo.Empty),
                Message.Assistant("Second answer", ResponseMetaInfo.Empty),
                beforeResponse = {
                    sessionsDuringModelCalls += fixture.persistence.committedSessions()
                },
            )
        val coordinator = fixture.koogCoordinator(model)
        withTimeout(10_000) { coordinator.run(firstMention(platform, chat)) }
        val original = fixture.persistence.committedSessions().single()
        val followUp =
            incoming(
                ChatConversationId("channel", "thread", platform),
                IncomingMessage(
                    "follow-up",
                    3,
                    author,
                    "What happened next?",
                    IncomingMessageType.PASSIVE_MESSAGE,
                ),
                chat,
            )

        withTimeout(10_000) { coordinator.run(followUp) }

        assertEquals(listOf(original), fixture.persistence.committedSessions())
        assertEquals(listOf(original), sessionsDuringModelCalls.last())
        assertEquals(listOf("First answer", "Second answer"), chat.replies)
        assertEquals(listOf(thread), chat.historyRequests)
        assertEquals(listOf("root", "mention", "follow-up"), fixture.userMessageIds(thread))
        val followUpPrompt = model.prompts.last().messages
        assertContains(
            followUpPrompt.filterIsInstance<Message.User>().first().textContent(),
            "Earlier thread context",
        )
        assertEquals(
            "First answer",
            followUpPrompt.filterIsInstance<Message.Assistant>().single().textContent(),
        )
        assertContains(followUpPrompt.last().textContent(), "What happened next?")
    }

    @ParameterizedTest(name = "{1} uses {2} as the session UID")
    @MethodSource("firstTurnUidCases")
    fun `a root mention or DM uses the same UID in SQLite and Koog`(
        conversation: ChatConversationId,
        messageType: IncomingMessageType,
        expectedUid: String,
    ) = runBlocking {
        val fixture = Fixture(dir, conversation.platform)
        val chat = StubChatAdapter()
        val sessionsDuringModelCalls = mutableListOf<List<Session>>()
        val model =
            QueuedPromptExecutor(Message.Assistant("First answer", ResponseMetaInfo.Empty)) {
                sessionsDuringModelCalls += fixture.persistence.committedSessions()
            }
        val history = spy(ConversationStateChatHistoryProvider(fixture.store))
        val coordinator = fixture.koogCoordinator(model, history)
        val trigger =
            incoming(
                conversation,
                IncomingMessage("message", 1, author, "What happened?", messageType),
                chat,
            )

        withTimeout(10_000) { coordinator.run(trigger) }

        val session = fixture.persistence.committedSessions().single()
        assertEquals(expectedUid, session.uid)
        assertEquals(
            assertNotNull(fixture.projects.getByUid(conversation.channelId).id),
            session.projectId,
        )
        assertEquals(listOf(session), sessionsDuringModelCalls.single())
        verify(history, atLeastOnce()).load(session.uid)
        assertEquals(listOf("First answer"), chat.replies)
    }

    @ParameterizedTest(name = "{0} uninvited passive input")
    @EnumSource(ChatPlatform::class)
    fun `ignored chat input leaves no committed session`(platform: ChatPlatform) = runBlocking {
        val fixture = Fixture(dir, platform)
        val coordinator =
            fixture.coordinator(
                AgentTurnExecutor { _, _, _ -> fail("Ignored input reached the agent") }
            )
        val chat = StubChatAdapter()
        val trigger =
            incoming(
                ChatConversationId("channel", "unknown-thread", platform),
                IncomingMessage(
                    "message",
                    1,
                    author,
                    "Talking to someone else",
                    IncomingMessageType.PASSIVE_MESSAGE,
                ),
                chat,
            )

        withTimeout(10_000) { coordinator.run(trigger) }

        assertTrue(fixture.persistence.committedSessions().isEmpty())
        assertFalse(fixture.store.exists(ConversationId("channel", "unknown-thread")))
        assertTrue(chat.replies.isEmpty())
    }

    private fun threadChat() =
        StubChatAdapter(
            history =
                listOf(
                    ChatMessage(
                        "root",
                        SessionMessageRole.USER,
                        author,
                        "Earlier thread context",
                        1,
                        emptyList(),
                    )
                )
        )

    private fun firstMention(platform: ChatPlatform, chat: StubChatAdapter) =
        incoming(
            ChatConversationId("channel", "thread", platform),
            IncomingMessage(
                "mention",
                2,
                author,
                "What happened?",
                IncomingMessageType.EXPLICIT_MENTION,
            ),
            chat,
        )

    private fun incoming(
        chatId: ChatConversationId,
        message: IncomingMessage,
        chat: StubChatAdapter,
    ) = TurnTrigger.Incoming(IncomingBatch(chatId, listOf(message)), chat)

    private class Fixture(dir: Path, private val platform: ChatPlatform) {
        private val config =
            AgentConfig("Sidekick", dir.resolve("state").toString(), dir.toString()).also {
                it.botUsername = "UBOT"
            }
        val store = FilesystemConversationStateStore(config, platform)
        val persistence = TaskPersistenceFixture(config)
        val projects = Projects(sqliteProjectsRepository(config), config, platform)

        fun userMessageIds(conversation: ConversationId) =
            store
                .load(conversation)
                .messages
                .filter { it.role == SessionMessageRole.USER }
                .map { it.id }

        fun koogCoordinator(
            model: QueuedPromptExecutor,
            history: ConversationStateChatHistoryProvider =
                ConversationStateChatHistoryProvider(store),
        ): TurnCoordinator {
            val koog =
                KoogConfig(
                    "test",
                    "Sidekick",
                    "",
                    "test",
                    "test",
                    "low",
                    "test",
                    "test",
                    "low",
                    "test",
                    "test",
                    "low",
                    "test",
                    10,
                )
            val agent =
                SidekickAgent(
                    config,
                    koog,
                    SystemPromptBuilder(config, platform),
                    TurnPromptBuilder(config, StubSkillsCatalog()),
                    mock(AgentToolCatalog::class.java) { ToolRegistry {} },
                    mock(McpServersRegistry::class.java) { emptyList<Nothing>() },
                    history,
                    TurnCheckpointPersistence(store),
                    WorkspaceFilesystemFactory(::LocalWorkspaceFilesystem),
                )
            return coordinator(
                AgentTurnExecutor { turn, adapter, steering ->
                    mockStatic(
                            Class.forName(
                                "com.github.uncomplexco.sidekick.application.agent.OpenRouterKt"
                            )
                        )
                        .use { openRouter ->
                            openRouter
                                .`when`<PromptExecutor> { koog.openRouterExecutor() }
                                .thenReturn(model)
                            yield()
                            agent.execute(turn, adapter, steering)
                        }
                }
            )
        }

        fun coordinator(agent: AgentTurnExecutor): TurnCoordinator {
            val manager =
                SessionManager(
                    store,
                    virtualPathsFactory(config, platform, projects),
                    SessionContextCompactor { _, _, _ -> error("Unexpected compaction") },
                    ProjectContexts(),
                )
            return TurnCoordinator(
                TurnAdmission(manager),
                manager,
                TurnParticipation(
                    config,
                    DeterministicParticipationClassifier(),
                    ParticipationClassifier {
                        TurnParticipationDecision.Respond(TurnParticipationReason.CLASSIFIER)
                    },
                ),
                agent,
                StubSkillsCatalog(),
                usersService(),
                projects,
                persistence.sessions,
            )
        }
    }

    companion object {
        @JvmStatic
        fun firstTurnUidCases() =
            listOf(
                Arguments.of(
                    ChatConversationId("root-channel"),
                    IncomingMessageType.EXPLICIT_MENTION,
                    "root-channel:message",
                ),
                Arguments.of(
                    ChatConversationId(
                        "dm-channel",
                        platform = ChatPlatform.DISCORD,
                        kind = ChatConversationKind.DIRECT_MESSAGE,
                    ),
                    IncomingMessageType.ASSISTANT_MESSAGE,
                    "dm-channel:",
                ),
            )
    }
}
