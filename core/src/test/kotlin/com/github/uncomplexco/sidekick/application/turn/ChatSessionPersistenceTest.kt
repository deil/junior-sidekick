package com.github.uncomplexco.sidekick.application.turn

import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.ResponseMetaInfo
import com.github.uncomplexco.sidekick.adapters.files.FilesystemConversationStateStore
import com.github.uncomplexco.sidekick.adapters.files.LocalWorkspaceFilesystem
import com.github.uncomplexco.sidekick.adapters.sqlite.SqliteConfiguration
import com.github.uncomplexco.sidekick.adapters.sqlite.SqliteIncomingMessagesRepository
import com.github.uncomplexco.sidekick.adapters.sqlite.SqliteProjectsRepository
import com.github.uncomplexco.sidekick.adapters.sqlite.SqliteSessionsRepository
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
import com.github.uncomplexco.sidekick.application.chat.ChatMessage
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageQueue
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
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.application.turn.checkpoints.TurnCheckpointPersistence
import com.github.uncomplexco.sidekick.ports.ParticipationClassifier
import com.github.uncomplexco.sidekick.ports.filesystem.WorkspaceFilesystemFactory
import com.github.uncomplexco.sidekick.testing.StubChatAdapter
import com.github.uncomplexco.sidekick.testing.StubSkillsCatalog
import com.github.uncomplexco.sidekick.testing.usersService
import com.github.uncomplexco.sidekick.testing.virtualPathsFactory
import java.nio.file.Path
import java.time.Instant
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockStatic
import org.mockito.Mockito.spy
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.springframework.dao.DataAccessException
import org.sqlite.SQLiteErrorCode
import org.sqlite.SQLiteException

class ChatSessionPersistenceTest {
    @TempDir lateinit var dir: Path

    @ParameterizedTest(name = "{0} mid-thread mention and passive follow-up")
    @EnumSource(ChatPlatform::class)
    fun `admitted chat turns share one committed session and continue Koog history`(
        platform: ChatPlatform
    ) = runBlocking {
        val fixture = Fixture(dir, platform)
        val conversation = ConversationId("channel", "thread")
        val chatId = ChatConversationId("channel", "thread", platform)
        val author = MessageAuthor("alice", "Alice")
        val chat =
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
        val sessionsDuringModelCalls = mutableListOf<List<Session>>()
        val model =
            QueuedPromptExecutor(
                Message.Assistant("First answer", ResponseMetaInfo.Empty),
                Message.Assistant("Second answer", ResponseMetaInfo.Empty),
                beforeResponse = { sessionsDuringModelCalls += fixture.committedSessions() },
            )
        val history = spy(ConversationStateChatHistoryProvider(fixture.store))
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
                fixture.config,
                koog,
                SystemPromptBuilder(fixture.config, platform),
                TurnPromptBuilder(fixture.config, StubSkillsCatalog()),
                mock(AgentToolCatalog::class.java) { ToolRegistry {} },
                mock(McpServersRegistry::class.java) { emptyList<Nothing>() },
                history,
                TurnCheckpointPersistence(fixture.store),
                WorkspaceFilesystemFactory(::LocalWorkspaceFilesystem),
            )
        val coordinator =
            fixture.coordinator(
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
                            agent.execute(turn, adapter, steering)
                        }
                }
            )

        val jobs = SupervisorJob()
        SidekickCoroutineScope(CoroutineScope(jobs)).use { scope ->
            val queue = fixture.queue(scope, coordinator)
            queue.enqueue(
                chatId,
                IncomingMessage(
                    "mention",
                    2,
                    author,
                    "What happened?",
                    IncomingMessageType.EXPLICIT_MENTION,
                ),
                chat,
            )
            withTimeout(10_000) { jobs.children.toList().joinAll() }
            queue.enqueue(
                chatId,
                IncomingMessage(
                    "follow-up",
                    3,
                    author,
                    "What happened next?",
                    IncomingMessageType.PASSIVE_MESSAGE,
                ),
                chat,
            )
            withTimeout(10_000) { jobs.children.toList().joinAll() }
        }

        val session = fixture.committedSessions().single()
        assertEquals("channel:thread", session.uid)
        assertEquals(fixture.projects.getByUid("channel").id, session.projectId)
        assertEquals(listOf(listOf(session), listOf(session)), sessionsDuringModelCalls)
        verify(history, times(2)).load(session.uid)
        assertEquals(listOf("First answer", "Second answer"), chat.replies)
        assertEquals(listOf(conversation), chat.historyRequests)
        assertEquals(
            listOf("root", "mention", "follow-up"),
            fixture.store
                .load(conversation)
                .messages
                .filter { it.role == SessionMessageRole.USER }
                .map { it.id },
        )
        val followUpPrompt = model.prompts[1].messages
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

    @ParameterizedTest(name = "{0} uninvited passive input")
    @EnumSource(ChatPlatform::class)
    fun `ignored chat input leaves no committed session`(platform: ChatPlatform) = runBlocking {
        val fixture = Fixture(dir, platform)
        val coordinator =
            fixture.coordinator(
                AgentTurnExecutor { _, _, _ ->
                    error("Ignored input reached the agent")
                }
            )
        val chat = StubChatAdapter()
        val author = MessageAuthor("alice", "Alice")
        val jobs = SupervisorJob()

        SidekickCoroutineScope(CoroutineScope(jobs)).use { scope ->
            val queue = fixture.queue(scope, coordinator)
            queue.enqueue(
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
            withTimeout(10_000) { jobs.children.toList().joinAll() }
        }

        assertTrue(fixture.committedSessions().isEmpty())
        assertTrue(chat.replies.isEmpty())
    }

    @Test
    fun `idempotent insert preserves an existing nullable-project session and strict insert still fails`() {
        val fixture = Fixture(dir, ChatPlatform.SLACK)
        val start = Instant.parse("2026-01-01T00:00:00Z")
        val original = fixture.sessions.insert("channel:thread", null, start)

        val inserted = fixture.sessions.insertIfAbsent(original.uid, null, start.plusSeconds(1))
        val failure =
            assertFailsWith<DataAccessException> {
                fixture.sessions.insert(original.uid, null, start.plusSeconds(2))
            }

        assertFalse(inserted)
        assertEquals(
            SQLiteErrorCode.SQLITE_CONSTRAINT_UNIQUE,
            assertIs<SQLiteException>(failure.mostSpecificCause).resultCode,
        )
        assertEquals(listOf(original), fixture.committedSessions())
    }

    private class Fixture(dir: Path, private val platform: ChatPlatform) {
        val config =
            AgentConfig("Sidekick", dir.resolve("state").toString(), dir.toString()).also {
                it.botUsername = "UBOT"
            }
        val store = FilesystemConversationStateStore(config, platform)
        private val configuration = SqliteConfiguration()
        private val dataSource = configuration.sidekickDataSource(config)
        private val jdbc = configuration.sidekickJdbcClient(dataSource)
        private val transactions = configuration.sidekickTransactions(dataSource)
        val sessions = SqliteSessionsRepository(jdbc)
        val projects = Projects(SqliteProjectsRepository(jdbc, transactions), config, platform)

        fun coordinator(agent: AgentTurnExecutor): TurnCoordinator {
            val manager =
                SessionManager(
                    store,
                    virtualPathsFactory(config, platform),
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
                sessions,
            )
        }

        fun queue(scope: SidekickCoroutineScope, coordinator: TurnCoordinator) =
            IncomingMessageQueue(
                scope,
                coordinator,
                SqliteIncomingMessagesRepository(jdbc, transactions),
            )

        fun committedSessions(): List<Session> =
            jdbc
                .sql("SELECT id, uid, project_id, started_at FROM sessions")
                .query { row, _ ->
                    Session(
                        row.getLong("id"),
                        row.getString("uid"),
                        row.getLong("project_id").takeUnless { row.wasNull() },
                        Instant.parse(row.getString("started_at")),
                    )
                }
                .list()
    }
}
