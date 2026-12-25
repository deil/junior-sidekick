package com.github.uncomplexco.sidekick.usecases

import com.github.uncomplexco.sidekick.adapters.files.FilesystemConversationStateStore
import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.agent.AgentResponse
import com.github.uncomplexco.sidekick.application.agent.AgentSteering
import com.github.uncomplexco.sidekick.application.agent.AgentTurnExecutor
import com.github.uncomplexco.sidekick.application.agent.TurnExecutionResult
import com.github.uncomplexco.sidekick.application.chat.ChatConversationId
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.ChatUserDetails
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageQueue
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageType
import com.github.uncomplexco.sidekick.application.context.ProjectContexts
import com.github.uncomplexco.sidekick.application.context.SessionContextCompactor
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.conversation.SessionManager
import com.github.uncomplexco.sidekick.application.core.Projects
import com.github.uncomplexco.sidekick.application.core.User
import com.github.uncomplexco.sidekick.application.core.UsersService
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.application.stats.AgentStats
import com.github.uncomplexco.sidekick.application.stats.AgentUsageStats
import com.github.uncomplexco.sidekick.application.turn.DeterministicParticipationClassifier
import com.github.uncomplexco.sidekick.application.turn.LlmParticipationClassifier
import com.github.uncomplexco.sidekick.application.turn.TurnCoordinator
import com.github.uncomplexco.sidekick.application.turn.TurnParticipation
import com.github.uncomplexco.sidekick.ports.UsersRepository
import com.github.uncomplexco.sidekick.testing.InMemoryChatSessions
import com.github.uncomplexco.sidekick.testing.InMemoryIncomingMessagesRepository
import com.github.uncomplexco.sidekick.testing.InMemoryProjectsRepository
import com.github.uncomplexco.sidekick.testing.StubChatAdapter
import com.github.uncomplexco.sidekick.testing.StubSkillsCatalog
import com.github.uncomplexco.sidekick.testing.sqliteUsersRepository
import com.github.uncomplexco.sidekick.testing.virtualPathsFactory
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.mockito.Mockito.mock

class ChatUserAdmissionTest {
    @TempDir lateinit var directory: Path
    private val now = Instant.parse("2026-11-08T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)

    private fun config() =
        AgentConfig(
            "Sidekick",
            directory.resolve("state").toString(),
            directory.resolve("workspace").toString(),
        )

    private fun message(
        userId: String = "U123",
        type: IncomingMessageType = IncomingMessageType.EXPLICIT_MENTION,
    ) =
        IncomingMessage(
            "1700000000.000",
            1000,
            MessageAuthor(userId, "Incoming display name"),
            "<@UBOT> help",
            type,
        )

    private fun command(
        chat: StubChatAdapter,
        message: IncomingMessage = message(),
        conversationId: ChatConversationId = ChatConversationId("C123"),
    ) = ReceiveChatMessageUsecase.Command(conversationId, message, chat)

    @Test
    fun `admitted chat user is provisioned from adapter details`() = runBlocking {
        // Arrange
        val config = config()
        val users = sqliteUsersRepository(config)
        val harness = harness(config, users)
        val chat =
            StubChatAdapter(
                mapOf("U123" to ChatUserDetails("Ada", "ada@example.com", "THOME", false, true))
            )

        // Act
        harness.runAndWait(command(chat))

        // Assert
        val user = sqliteUsersRepository(config).findByChatId("U123")
        assertNotNull(user)
        assertNotNull(user.id)
        assertEquals("Ada", user.name)
        assertEquals("ada@example.com", user.email)
        assertEquals("U123", user.chatId)
        assertNull(user.idpId)
        assertEquals(now, user.createdAt)
        assertEquals(now, user.lastSeenAt)
        assertEquals("THOME", user.chatWorkspaceId)
        assertEquals(false, user.isBot)
        assertEquals(true, user.isGuest)
        assertEquals(now, user.chatDetailsUpdatedAt)
        assertEquals(listOf("Done"), chat.replies)
    }

    @Test
    fun `ignored message does not provision or look up chat details`() = runBlocking {
        // Arrange
        val config = config()
        val users = sqliteUsersRepository(config)
        val harness = harness(config, users)
        val chat = StubChatAdapter(mapOf("U123" to ChatUserDetails("Ada", "ada@example.com")))

        // Act
        val result =
            harness.runAndWait(command(chat, message(type = IncomingMessageType.PASSIVE_MESSAGE)))

        // Assert
        assertEquals(ReceiveChatMessageUsecase.Result.Ignored, result)
        assertNull(sqliteUsersRepository(config).findByChatId("U123"))
        assertTrue(chat.requestedUsers.isEmpty())
        assertTrue(chat.replies.isEmpty())
    }

    @Test
    fun `known chat user with complete metadata does not fetch profile even without email`() =
        runBlocking {
            // Arrange
            val config = config()
            val users = sqliteUsersRepository(config)
            users.add(
                User(
                    "Ada",
                    null,
                    null,
                    Instant.parse("2026-11-01T12:00:00Z"),
                    chatId = "U123",
                    lastSeenAt = Instant.parse("2026-11-07T12:00:00Z"),
                    chatWorkspaceId = "THOME",
                    isBot = false,
                    isGuest = false,
                    chatDetailsUpdatedAt = Instant.parse("2026-11-01T12:00:00Z"),
                )
            )
            val original = users.findByChatId("U123")
            val harness = harness(config, users)
            val chat = StubChatAdapter()

            // Act
            harness.runAndWait(command(chat))

            // Assert
            assertNotNull(original)
            assertEquals(
                original.copy(lastSeenAt = now),
                sqliteUsersRepository(config).findByChatId("U123"),
            )
            assertTrue(chat.requestedUsers.isEmpty())
            assertEquals(listOf("Done"), chat.replies)
        }

    @Test
    fun `failed metadata lookup preserves user and records activity`() = runBlocking {
        // Arrange
        val config = config()
        val users = sqliteUsersRepository(config)
        users.add(User("Ada", "ada@example.com", "google-ada", Instant.EPOCH, chatId = "U123"))
        val original = users.findByChatId("U123")!!
        val harness = harness(config, users)
        val chat = StubChatAdapter()

        // Act
        harness.runAndWait(command(chat))

        // Assert
        val stored = sqliteUsersRepository(config).findByChatId("U123")
        assertEquals(original.copy(lastSeenAt = now), stored)
        assertTrue(stored!!.isMissingChatMetadata)
        assertEquals(listOf("U123"), chat.requestedUsers)
        assertEquals(listOf("Done"), chat.replies)
    }

    @ParameterizedTest(
        name = "backfill workspace={0}, bot={1}, guest={2} without replacing user identity"
    )
    @CsvSource(
        ", , ",
        ", false, false",
        "THOME, , false",
        "THOME, false, ",
    )
    fun `missing metadata is backfilled on the next interaction`(
        workspaceId: String?,
        isBot: Boolean?,
        isGuest: Boolean?,
    ) = runBlocking {
        // Arrange
        val config = config()
        val users = sqliteUsersRepository(config)
        users.add(
            User(
                "Web Ada",
                "ada@example.com",
                "google-ada",
                Instant.EPOCH,
                chatId = "U123",
                chatWorkspaceId = workspaceId,
                isBot = isBot,
                isGuest = isGuest,
            )
        )
        val original = users.findByChatId("U123")!!
        val harness = harness(config, users)
        val chat =
            StubChatAdapter(
                mapOf(
                    "U123" to
                        ChatUserDetails("Slack Ada", "different@example.com", "THOME", false, false)
                )
            )

        // Act
        harness.runAndWait(command(chat))

        // Assert
        val stored = sqliteUsersRepository(config).findByChatId("U123")
        assertEquals(
            original.copy(
                chatWorkspaceId = "THOME",
                isBot = false,
                isGuest = false,
                chatDetailsUpdatedAt = now,
                lastSeenAt = now,
            ),
            stored,
        )
        assertEquals(false, stored!!.isMissingChatMetadata)
        assertEquals(listOf("U123"), chat.requestedUsers)
        assertEquals(listOf("Done"), chat.replies)
    }

    @Test
    fun `partial lookup preserves known metadata and remains incomplete`() = runBlocking {
        // Arrange
        val config = config()
        val users = sqliteUsersRepository(config)
        users.add(User("Ada", null, null, Instant.EPOCH, chatId = "U123", isBot = false))
        val original = users.findByChatId("U123")!!
        val harness = harness(config, users)
        val chat = StubChatAdapter(mapOf("U123" to ChatUserDetails("Ada", null, "THOME")))

        // Act
        harness.runAndWait(command(chat))

        // Assert
        val stored = sqliteUsersRepository(config).findByChatId("U123")
        assertEquals(
            original.copy(chatWorkspaceId = "THOME", chatDetailsUpdatedAt = now, lastSeenAt = now),
            stored,
        )
        assertTrue(stored!!.isMissingChatMetadata)
        assertEquals(listOf("Done"), chat.replies)
    }

    @Test
    fun `new chat identity links to an existing web user with the same email`() = runBlocking {
        // Arrange
        val config = config()
        val users = sqliteUsersRepository(config)
        users.add(
            User("Web Ada", "ada@example.com", "google-ada", Instant.parse("2026-11-01T12:00:00Z"))
        )
        val original = users.findAllByIdpId("google-ada").single()
        val harness = harness(config, users)
        val chat =
            StubChatAdapter(
                mapOf(
                    "U123" to ChatUserDetails("Slack Ada", "ada@example.com", "THOME", false, false)
                )
            )

        // Act
        harness.runAndWait(command(chat))

        // Assert
        assertEquals(
            original.copy(
                chatId = "U123",
                lastSeenAt = now,
                chatWorkspaceId = "THOME",
                isBot = false,
                isGuest = false,
                chatDetailsUpdatedAt = now,
            ),
            sqliteUsersRepository(config).findByChatId("U123"),
        )
        assertEquals(listOf("Done"), chat.replies)
    }

    @Test
    fun `new bot without email is persisted with chat metadata`() = runBlocking {
        // Arrange
        val config = config()
        val users = sqliteUsersRepository(config)
        val harness = harness(config, users)
        val chat =
            StubChatAdapter(
                mapOf("U123" to ChatUserDetails("Build bot", null, "TEXTERNAL", true, false))
            )

        // Act
        harness.runAndWait(command(chat))

        // Assert
        val user = sqliteUsersRepository(config).findByChatId("U123")
        assertNotNull(user)
        assertNull(user.email)
        assertEquals("TEXTERNAL", user.chatWorkspaceId)
        assertEquals(true, user.isBot)
        assertEquals(false, user.isGuest)
        assertEquals(now, user.chatDetailsUpdatedAt)
        assertEquals(listOf("Done"), chat.replies)
    }

    @Test
    fun `authors without emails remain separate users with unknown chat metadata`() = runBlocking {
        // Arrange
        val config = config()
        val users = sqliteUsersRepository(config)
        val harness = harness(config, users)
        val chat =
            StubChatAdapter(
                mapOf(
                    "U123" to ChatUserDetails("Ada", null),
                    "U456" to ChatUserDetails("Grace", null),
                )
            )
        val thread = ChatConversationId("C123", "1700000000.000")

        // Act
        harness.usecase.execute(command(chat, message(), thread))
        harness.usecase.execute(command(chat, message("U456").copy(id = "1700000001.000"), thread))
        harness.joinTurns()

        // Assert
        val persisted = sqliteUsersRepository(config)
        val ada = persisted.findByChatId("U123")
        val grace = persisted.findByChatId("U456")
        assertNotNull(ada)
        assertNotNull(grace)
        assertEquals("Ada", ada.name)
        assertEquals("Grace", grace.name)
        assertNull(ada.email)
        assertNull(grace.email)
        assertNull(ada.chatWorkspaceId)
        assertNull(ada.isBot)
        assertNull(ada.isGuest)
        assertTrue(chat.replies.isNotEmpty())
    }

    @Test
    fun `missing adapter details leaves user unprovisioned and allows the turn`() = runBlocking {
        // Arrange
        val config = config()
        val users = sqliteUsersRepository(config)
        val harness = harness(config, users)
        val chat = StubChatAdapter()

        // Act
        harness.runAndWait(command(chat))

        // Assert
        assertNull(sqliteUsersRepository(config).findByChatId("U123"))
        assertEquals(listOf("U123"), chat.requestedUsers)
        assertEquals(listOf("Done"), chat.replies)
    }

    @Test
    fun `steering messages provision their authors at ingress without duplicate lookup at drain`() =
        runBlocking {
            // Arrange
            val config = config()
            val users = sqliteUsersRepository(config)
            val agentStarted = CompletableDeferred<Unit>()
            val allowDrain = CompletableDeferred<Unit>()
            val harness =
                harness(config, users) { steering ->
                    agentStarted.complete(Unit)
                    allowDrain.await()
                    steering.drain()
                }
            val chat =
                StubChatAdapter(
                    mapOf(
                        "U123" to ChatUserDetails("Ada", "ada@example.com"),
                        "U456" to ChatUserDetails("Grace", "grace@example.com"),
                    )
                )
            val thread = ChatConversationId("C123", "1700000000.000")

            // Act
            withTimeout(10_000) {
                harness.usecase.execute(command(chat, message(), thread))
                agentStarted.await()
                harness.usecase.execute(
                    command(
                        chat,
                        message("U456", IncomingMessageType.PASSIVE_MESSAGE)
                            .copy(id = "1700000001.000"),
                        thread,
                    )
                )
                val lookupsBeforeDrain = chat.requestedUsers.toList()
                allowDrain.complete(Unit)
                harness.joinTurns()

                // Assert
                assertEquals(listOf("U123", "U456"), lookupsBeforeDrain)
                assertEquals(listOf("U123", "U456"), chat.requestedUsers)
                val persisted = sqliteUsersRepository(config)
                assertEquals("ada@example.com", persisted.findByChatId("U123")?.email)
                assertEquals("grace@example.com", persisted.findByChatId("U456")?.email)
                assertEquals(now, persisted.findByChatId("U456")?.lastSeenAt)
                assertEquals(listOf("Done"), chat.replies)
            }
        }

    @Test
    fun `each initial and steering message records its author individually at ingress`() =
        runBlocking {
            // Arrange
            val config = config()
            val users = sqliteUsersRepository(config)
            val agentStarted = CompletableDeferred<Unit>()
            val allowDrain = CompletableDeferred<Unit>()
            val harness =
                harness(config, users) { steering ->
                    agentStarted.complete(Unit)
                    allowDrain.await()
                    steering.drain()
                }
            val chat = StubChatAdapter(mapOf("U123" to ChatUserDetails("Ada", "ada@example.com")))
            val thread = ChatConversationId("C123", "1700000000.000")

            // Act
            withTimeout(10_000) {
                harness.usecase.execute(command(chat, message(), thread))
                agentStarted.await()
                harness.usecase.execute(
                    command(chat, message().copy(id = "1700000001.000"), thread)
                )
                harness.usecase.execute(
                    command(chat, message().copy(id = "1700000002.000"), thread)
                )
                harness.usecase.execute(
                    command(chat, message().copy(id = "1700000003.000"), thread)
                )
                val lookupsBeforeDrain = chat.requestedUsers.toList()
                allowDrain.complete(Unit)
                harness.joinTurns()

                // Assert
                assertEquals(listOf("U123", "U123", "U123", "U123"), lookupsBeforeDrain)
                assertEquals(listOf("U123", "U123", "U123", "U123"), chat.requestedUsers)
                val stored = assertNotNull(sqliteUsersRepository(config).findByChatId("U123"))
                assertEquals("ada@example.com", stored.email)
                assertEquals(now, stored.lastSeenAt)
                assertEquals(listOf("Done"), chat.replies)
            }
        }

    private fun harness(
        config: AgentConfig,
        users: UsersRepository,
        duringExecution: suspend (AgentSteering) -> Unit = {},
    ): Harness {
        config.botUsername = "UBOT"
        val sessions =
            SessionManager(
                FilesystemConversationStateStore(config, ChatPlatform.SLACK),
                virtualPathsFactory(config, ChatPlatform.SLACK),
                SessionContextCompactor { _, _, _ -> error("Unexpected compaction") },
                ProjectContexts(),
            )
        val coordinator =
            TurnCoordinator(
                sessions,
                TurnParticipation(
                    config,
                    DeterministicParticipationClassifier(),
                    mock(LlmParticipationClassifier::class.java),
                ),
                AgentTurnExecutor { _, _, _, steering ->
                    duringExecution(steering)
                    TurnExecutionResult.Completed(
                        AgentResponse("Done"),
                        AgentStats("normal", AgentUsageStats()),
                    )
                },
                StubSkillsCatalog(),
            )
        val job = SupervisorJob()
        val queue =
            IncomingMessageQueue(
                SidekickCoroutineScope(CoroutineScope(job)),
                coordinator,
                InMemoryIncomingMessagesRepository(),
            )
        val usecase =
            ReceiveChatMessageUsecase(
                queue,
                InMemoryChatSessions().chatSubscriptions,
                Projects(InMemoryProjectsRepository(), ChatPlatform.SLACK),
                UsersService(users, clock),
            )
        return Harness(usecase, job)
    }

    private class Harness(
        val usecase: ReceiveChatMessageUsecase,
        private val job: kotlinx.coroutines.CompletableJob,
    ) {
        suspend fun runAndWait(
            command: ReceiveChatMessageUsecase.Command
        ): ReceiveChatMessageUsecase.Result {
            val result = usecase.execute(command)
            joinTurns()
            return result
        }

        suspend fun joinTurns() {
            withTimeout(10_000) { job.children.toList().forEach { it.join() } }
        }
    }
}
