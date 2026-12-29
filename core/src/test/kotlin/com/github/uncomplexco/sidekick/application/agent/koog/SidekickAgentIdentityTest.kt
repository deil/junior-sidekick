package com.github.uncomplexco.sidekick.application.agent.koog

import com.github.uncomplexco.sidekick.adapters.files.FilesystemConversationStateStore
import com.github.uncomplexco.sidekick.adapters.files.LocalWorkspaceFilesystem
import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.agent.tools.ToolCatalogFactory
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.context.ProjectContexts
import com.github.uncomplexco.sidekick.application.context.SessionContextCompactor
import com.github.uncomplexco.sidekick.application.context.SystemPromptBuilder
import com.github.uncomplexco.sidekick.application.context.TurnPromptBuilder
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.conversation.SessionManager
import com.github.uncomplexco.sidekick.application.conversation.SessionMessage
import com.github.uncomplexco.sidekick.application.conversation.SessionMessageRole
import com.github.uncomplexco.sidekick.application.turn.TurnContext
import com.github.uncomplexco.sidekick.application.turn.checkpoints.TurnCheckpointPersistence
import com.github.uncomplexco.sidekick.ports.filesystem.WorkspaceFilesystemFactory
import com.github.uncomplexco.sidekick.testing.RecordingToolCatalog
import com.github.uncomplexco.sidekick.testing.RecordingToolCatalogFactory
import com.github.uncomplexco.sidekick.testing.StubChatAdapter
import com.github.uncomplexco.sidekick.testing.StubSkillsCatalog
import com.github.uncomplexco.sidekick.testing.testKoogConfig
import com.github.uncomplexco.sidekick.testing.virtualPathsFactory
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Named
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

class SidekickAgentIdentityTest {
    @TempDir lateinit var dir: Path

    private val config by lazy {
        AgentConfig("Sidekick", dir.resolve("state").toString(), dir.toString())
    }
    private val store by lazy { FilesystemConversationStateStore(config, ChatPlatform.SLACK) }

    @ParameterizedTest(name = "{displayName}: {0}")
    @MethodSource("initialBatches")
    fun `resolves requester from the initial batch and propagates catalog creation failure`(
        secondAuthor: String,
        requester: MessageAuthor?,
    ) = runBlocking {
        // Arrange
        val input = listOf(message("m1", "alice"), message("m2", secondAuthor))
        val context = recordInitial(input)
        val unavailable = IllegalStateException("Tool catalog unavailable")
        val factory = RecordingToolCatalogFactory { throw unavailable }
        val agent = agent(context, factory)

        // Act
        val failure = assertFailsWith<IllegalStateException> { agent.run(input) }

        // Assert
        assertSame(unavailable, failure)
        val creation = factory.creations.single()
        assertSame(context.conversation, creation.conversation)
        assertEquals(requester, creation.requester)
    }

    @Test
    fun `closes the catalog once and propagates a tool binding failure`() = runBlocking {
        // Arrange
        val input = listOf(message("m1", "alice"), message("m2", "alice"))
        val context = recordInitial(input)
        val bindingFailure = IllegalStateException("Tool binding failed")
        val catalog = RecordingToolCatalog { throw bindingFailure }
        val agent = agent(context, RecordingToolCatalogFactory { catalog })

        // Act
        val failure = assertFailsWith<IllegalStateException> { agent.run(input) }

        // Assert
        assertSame(bindingFailure, failure)
        assertEquals(1, catalog.closeCount)
    }

    private suspend fun recordInitial(input: List<SessionMessage>): TurnContext {
        val sessions =
            SessionManager(
                store,
                virtualPathsFactory(config, ChatPlatform.SLACK),
                SessionContextCompactor { _, _, _ -> "summary" },
                ProjectContexts(),
            )
        val conversationId = ConversationId("C123", "thread")
        return sessions.recordIncomingMessages(
            conversationId,
            false,
            { emptyList() },
            input,
            emptyList(),
            sessions.resolveProjectContext(conversationId),
        )
    }

    private fun agent(context: TurnContext, factory: ToolCatalogFactory) =
        SidekickAgent(
            config,
            testKoogConfig(),
            SystemPromptBuilder(config, ChatPlatform.SLACK),
            TurnPromptBuilder(config, StubSkillsCatalog()),
            factory,
            ConversationStateChatHistoryProvider(store),
            TurnCheckpointPersistence(store),
            WorkspaceFilesystemFactory(::LocalWorkspaceFilesystem),
            context = context,
            inbox = { emptyList() },
            output = StubChatAdapter().output,
        )

    private fun message(id: String, author: String) =
        SessionMessage(
            id = id,
            role = SessionMessageRole.USER,
            author = MessageAuthor(author, author),
            text = "request $id",
            createdAtMs = 1,
        )

    companion object {
        @JvmStatic
        fun initialBatches() =
            listOf(
                Arguments.of(Named.of("one author", "alice"), MessageAuthor("alice", "alice")),
                Arguments.of(Named.of("multiple authors", "bob"), null),
            )
    }
}
