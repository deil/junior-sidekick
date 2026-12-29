package com.github.uncomplexco.sidekick.application.agent.koog

import ai.koog.prompt.executor.clients.openrouter.OpenRouterParams
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.ResponseMetaInfo
import com.github.uncomplexco.sidekick.adapters.files.FilesystemConversationStateStore
import com.github.uncomplexco.sidekick.adapters.files.LocalWorkspaceFilesystem
import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.agent.AgentInbox
import com.github.uncomplexco.sidekick.application.agent.KoogConfig
import com.github.uncomplexco.sidekick.application.agent.LlmProfile
import com.github.uncomplexco.sidekick.application.agent.ReasoningEffort
import com.github.uncomplexco.sidekick.application.agent.TurnExecutionResult
import com.github.uncomplexco.sidekick.application.agent.skills.Skill
import com.github.uncomplexco.sidekick.application.agent.skills.SkillCatalog
import com.github.uncomplexco.sidekick.application.agent.tools.ToolCatalogFactory
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.IncomingChatFile
import com.github.uncomplexco.sidekick.application.context.ProjectContexts
import com.github.uncomplexco.sidekick.application.context.SessionContextCompactor
import com.github.uncomplexco.sidekick.application.context.SystemPromptBuilder
import com.github.uncomplexco.sidekick.application.context.TurnPromptBuilder
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.conversation.ExplicitSkillInvocation
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.conversation.SessionManager
import com.github.uncomplexco.sidekick.application.conversation.SessionMessage
import com.github.uncomplexco.sidekick.application.conversation.SessionMessageRole
import com.github.uncomplexco.sidekick.application.turn.RecordedTurn
import com.github.uncomplexco.sidekick.application.turn.TurnContext
import com.github.uncomplexco.sidekick.application.turn.checkpoints.TurnCheckpointPersistence
import com.github.uncomplexco.sidekick.ports.filesystem.WorkspaceFilesystemFactory
import com.github.uncomplexco.sidekick.testing.ContextTools
import com.github.uncomplexco.sidekick.testing.RecordingAgentInbox
import com.github.uncomplexco.sidekick.testing.RecordingToolCatalog
import com.github.uncomplexco.sidekick.testing.RecordingToolCatalogFactory
import com.github.uncomplexco.sidekick.testing.StubChatAdapter
import com.github.uncomplexco.sidekick.testing.StubSkillsCatalog
import com.github.uncomplexco.sidekick.testing.virtualPathsFactory
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Named
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

class SidekickAgentSteeringTest {
    @TempDir lateinit var dir: Path

    private val config by lazy {
        AgentConfig("Sidekick", dir.resolve("state").toString(), dir.toString()).also {
            it.botUsername = "bot"
        }
    }
    private val store by lazy { FilesystemConversationStateStore(config, ChatPlatform.SLACK) }
    private val sessions by lazy {
        SessionManager(
            store,
            virtualPathsFactory(config, ChatPlatform.SLACK),
            SessionContextCompactor { _, _, _ -> "summary" },
            ProjectContexts(),
        )
    }
    private val conversation = ConversationId("C123", "thread")

    @ParameterizedTest(name = "{displayName}: {0}")
    @MethodSource("stopCases")
    fun `Stop interrupts the turn without another model request and closes the catalog once`(
        case: StopCase
    ) = runBlocking {
        // Arrange
        val turn = record(message("m1", "alice"), message("m2", "alice"))
        val stop = StopRun(turn, case)

        // Act
        val result = stop.agent.run(turn.input)

        // Assert
        assertIs<TurnExecutionResult.Stopped>(result)
        assertEquals(case.expectedTargets, stop.tools.targets)
        assertEquals(1, stop.executor.prompts.size)
        assertEquals(case.expectedToolCalls, result.stats.usage.toolCallCount)
        assertEquals(1, stop.catalog.closeCount)
        assertStoppedHistory(store.load(conversation).koogMessages)
    }

    @ParameterizedTest(name = "{displayName}: {0}")
    @MethodSource("stopCases")
    fun `next turn after Stop receives the interrupted tool results and the fresh input`(
        case: StopCase
    ) = runBlocking {
        // Arrange
        val first = record(message("m1", "alice"), message("m2", "alice"))
        val stop = StopRun(first, case)
        val stopped = stop.agent.run(first.input)
        val next = record(message("m3", "alice", text = "What is two plus two?"))
        val executor = QueuedPromptExecutor(Message.Assistant("Finished.", ResponseMetaInfo.Empty))
        val factory = RecordingToolCatalogFactory { RecordingToolCatalog(ContextTools()::bind) }
        val agent = createAgent(executor, factory, next) { null }

        // Act
        val result = agent.run(next.input)

        // Assert
        assertIs<TurnExecutionResult.Stopped>(stopped)
        assertIs<TurnExecutionResult.Completed>(result)
        val sent = executor.prompts.single().messages
        assertStoppedHistory(sent.dropLast(1))
        assertTrue(sent.last().textContent().contains("What is two plus two?"))
    }

    private inner class StopRun(turn: RecordedTurn, case: StopCase) {
        private val inbox = RecordingAgentInbox()
        val tools = ContextTools { case.onToolInspected(inbox) }
        val catalog = RecordingToolCatalog(tools::bind)
        val executor =
            QueuedPromptExecutor(
                toolCall("call-1", "call-2"),
                beforeResponse = { case.onModelResponse(inbox) },
            )
        val agent = createAgent(executor, RecordingToolCatalogFactory { catalog }, turn, inbox)
    }

    private fun assertStoppedHistory(messages: List<Message>) {
        val results = messages.flatMap { it.parts }.filterIsInstance<MessagePart.Tool.Result>()
        assertEquals(listOf("call-1", "call-2"), results.map { it.id })
        assertTrue(results.all { it.isError })
        assertTrue(results.all { it.output == "Tool execution was interrupted by the user." })
        assertEquals(
            1,
            messages.filterIsInstance<Message.Assistant>().size,
            "No synthetic assistant acknowledgement",
        )
        assertEquals(
            2,
            messages.filterIsInstance<Message.User>().count { user ->
                user.parts.none { it is MessagePart.Tool.Result }
            },
            "No synthetic user instruction",
        )
    }

    @ParameterizedTest(name = "{displayName}: {0}")
    @MethodSource("steeringCases")
    fun `steering preserves original identity and updates live tool targets files and individual prompts`(
        secondAuthor: String,
        requester: MessageAuthor?,
        expectedRequesterPrompts: Int,
    ) = runBlocking {
        // Arrange
        val turn = record(message("m1", "alice"), message("m2", secondAuthor))
        val tools = ContextTools()
        val catalog = RecordingToolCatalog(tools::bind)
        val factory = RecordingToolCatalogFactory { catalog }
        val executor =
            QueuedPromptExecutor(
                toolCall("call-1"),
                toolCall("call-2"),
                Message.Assistant("Finished.", ResponseMetaInfo.Empty),
            )
        val updates = ArrayDeque<suspend () -> RecordedTurn?>()
        updates.addLast {
            sessions.appendIncomingMessages(
                turn,
                listOf(
                    SessionMessage(
                        id = "m3",
                        role = SessionMessageRole.USER,
                        author = MessageAuthor("charlie", "charlie"),
                        text = "request m3",
                        createdAtMs = 3,
                        fileIds = listOf("f3"),
                        explicitSkillInvocation = ExplicitSkillInvocation("review"),
                    )
                ),
                listOf(file()),
            )
        }
        updates.addLast { null }
        val inbox = RecordingAgentInbox { updates.removeFirst().invoke() }
        val agent = createAgent(executor, factory, turn, inbox)

        // Act
        val result = agent.run(turn.input)

        // Assert
        assertIs<TurnExecutionResult.Completed>(result)
        assertEquals("Finished.", result.response.text)
        assertEquals(2, inbox.drainCount)
        assertEquals(
            listOf(RecordingToolCatalogFactory.Creation(turn.context.conversation, requester)),
            factory.creations,
        )
        assertEquals(1, catalog.closeCount)
        assertEquals(listOf("m2" to emptyList(), "m3" to listOf("f3")), tools.targets)
        assertEquals("m3", turn.context.lastMessageId)
        assertEquals(listOf("f3"), turn.context.sessionFiles.map { it.id })
        assertSteeringPrompts(executor, expectedRequesterPrompts)
        assertTrue(
            store.load(conversation).koogMessages.any {
                it.textContent().contains("[charlie] request m3")
            }
        )
    }

    private fun assertSteeringPrompts(
        executor: QueuedPromptExecutor,
        expectedRequesterPrompts: Int,
    ) {
        val users =
            executor.prompts[1].messages.filterIsInstance<Message.User>().filter {
                it.parts.none { part -> part is MessagePart.Tool.Result }
            }
        assertEquals(3, users.size)
        val steering = users.last().textContent()
        assertTrue(steering.contains("[charlie] request m3"))
        assertTrue(steering.contains("/review"))
        assertTrue(steering.contains("<attachment id=\"f3\">"))
        assertFalse(steering.contains("<requester>"))
        assertFalse(steering.contains("<runtime_context>"))
        assertEquals(
            expectedRequesterPrompts,
            users.count { it.textContent().contains("<requester>") },
        )
        assertEquals(
            3,
            executor.prompts.last().messages.filterIsInstance<Message.User>().count {
                it.parts.none { part -> part is MessagePart.Tool.Result }
            },
        )
    }

    private suspend fun record(vararg messages: SessionMessage): RecordedTurn =
        sessions.recordIncomingMessages(
            conversation,
            false,
            { emptyList() },
            messages.toList(),
            emptyList(),
            sessions.resolveProjectContext(conversation),
        )

    private fun createAgent(
        executor: QueuedPromptExecutor,
        factory: ToolCatalogFactory,
        turn: RecordedTurn,
        inbox: AgentInbox,
    ) =
        SidekickAgent(
            config,
            modelConfig(turn.context, executor),
            SystemPromptBuilder(config, ChatPlatform.SLACK),
            TurnPromptBuilder(
                config,
                StubSkillsCatalog(
                    SkillCatalog(listOf(Skill("review", "Review instructions", dir, true, true)))
                ),
            ),
            factory,
            ConversationStateChatHistoryProvider(store),
            TurnCheckpointPersistence(store),
            WorkspaceFilesystemFactory(::LocalWorkspaceFilesystem),
            context = turn.context,
            inbox = inbox,
            output = StubChatAdapter().output,
        )

    private fun modelConfig(ctx: TurnContext, executor: QueuedPromptExecutor): KoogConfig {
        val config = mock(KoogConfig::class.java)
        val profile = LlmProfile("test", "test", ReasoningEffort.LOW)
        `when`(config.profile(ctx.aiModelProfile)).thenReturn(profile)
        `when`(config.modelCapabilities()).thenReturn(listOf(LLMCapability.Tools))
        `when`(config.openRouterParams(profile, ctx.conversation.conversationId))
            .thenReturn(OpenRouterParams())
        `when`(config.maxAgentIterations).thenReturn(20)
        `when`(config.createOpenRouterExecutor()).thenReturn(executor)
        return config
    }

    private fun message(id: String, author: String, text: String = "request $id") =
        SessionMessage(
            id,
            SessionMessageRole.USER,
            MessageAuthor(author, author),
            text,
            createdAtMs = id.drop(1).toLong(),
        )

    private fun file() =
        IncomingChatFile(
            "f3",
            "report.txt",
            "text/plain",
            "txt",
            "https://files/report",
            "https://chat/report",
            "/data/report.txt",
        )

    private fun toolCall(vararg ids: String) =
        Message.Assistant(
            parts = ids.map { MessagePart.Tool.Call(it, "inspect", "{}") },
            metaInfo = ResponseMetaInfo.Empty,
        )

    class StopCase(
        val onModelResponse: (RecordingAgentInbox) -> Unit,
        val onToolInspected: (RecordingAgentInbox) -> Unit,
        val expectedTargets: List<Pair<String, List<String>>>,
        val expectedToolCalls: Int,
    )

    companion object {
        @JvmStatic
        fun stopCases() =
            listOf(
                Named.of(
                    "Stop before the tool batch",
                    StopCase(
                        onModelResponse = RecordingAgentInbox::requestStop,
                        onToolInspected = {},
                        expectedTargets = emptyList(),
                        expectedToolCalls = 0,
                    ),
                ),
                Named.of(
                    "Stop during the tool batch",
                    StopCase(
                        onModelResponse = {},
                        onToolInspected = RecordingAgentInbox::requestStop,
                        expectedTargets = listOf("m2" to emptyList(), "m2" to emptyList()),
                        expectedToolCalls = 2,
                    ),
                ),
            )

        @JvmStatic
        fun steeringCases() =
            listOf(
                Arguments.of(
                    Named.of("one initial author", "alice"),
                    MessageAuthor("alice", "alice"),
                    1,
                ),
                Arguments.of(Named.of("multiple initial authors", "bob"), null, 0),
            )
    }
}
