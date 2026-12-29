package com.github.uncomplexco.sidekick.usecases

import com.github.uncomplexco.sidekick.adapters.files.FilesystemConversationStateStore
import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.agent.AgentResponse
import com.github.uncomplexco.sidekick.application.agent.AgentTurnExecutor
import com.github.uncomplexco.sidekick.application.agent.TurnExecutionResult
import com.github.uncomplexco.sidekick.application.chat.ChatConversationId
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.ChatUserDetails
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageType
import com.github.uncomplexco.sidekick.application.context.ProjectContexts
import com.github.uncomplexco.sidekick.application.context.SessionContextCompactor
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.conversation.SessionManager
import com.github.uncomplexco.sidekick.application.core.User
import com.github.uncomplexco.sidekick.application.core.UsersService
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.application.stats.AgentStats
import com.github.uncomplexco.sidekick.application.stats.AgentUsageStats
import com.github.uncomplexco.sidekick.application.turn.DeterministicParticipationClassifier
import com.github.uncomplexco.sidekick.application.turn.TurnCoordinator
import com.github.uncomplexco.sidekick.application.turn.TurnParticipation
import com.github.uncomplexco.sidekick.ports.ParticipationClassifier
import com.github.uncomplexco.sidekick.ports.UsersRepository
import com.github.uncomplexco.sidekick.testing.ChatAdmissionFixture
import com.github.uncomplexco.sidekick.testing.ChatIngressFixture
import com.github.uncomplexco.sidekick.testing.InMemoryChatSessions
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class ChatUserAdmissionTest {
    @TempDir lateinit var directory: Path
    private val now = Instant.parse("2026-11-08T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val conversation = ConversationId("C123", "1700000000.000")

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
        val chat =
            StubChatAdapter(
                mapOf("U123" to ChatUserDetails("Ada", "ada@example.com", "THOME", false, true))
            )
        val harness = ChatAdmissionFixture(chat, users, clock)
        val request = command(chat)

        // Act
        val result = harness.runAndWait(request)

        // Assert
        harness.assertAdmitted(result, request)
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
    }

    @Test
    fun `ignored message does not provision or look up chat details`() = runBlocking {
        // Arrange
        val config = config()
        val users = sqliteUsersRepository(config)
        val chat = StubChatAdapter(mapOf("U123" to ChatUserDetails("Ada", "ada@example.com")))
        val harness = ChatAdmissionFixture(chat, users, clock)

        // Act
        val result =
            harness.runAndWait(command(chat, message(type = IncomingMessageType.PASSIVE_MESSAGE)))

        // Assert
        assertEquals(ReceiveChatMessageUsecase.Result.Ignored, result)
        assertTrue(harness.dispatched.isEmpty())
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
            val chat = StubChatAdapter()
            val harness = ChatAdmissionFixture(chat, users, clock)
            val request = command(chat)

            // Act
            val result = harness.runAndWait(request)

            // Assert
            harness.assertAdmitted(result, request)
            assertNotNull(original)
            assertEquals(
                original.copy(lastSeenAt = now),
                sqliteUsersRepository(config).findByChatId("U123"),
            )
            assertTrue(chat.requestedUsers.isEmpty())
        }

    @Test
    fun `failed metadata lookup preserves user and records activity`() = runBlocking {
        // Arrange
        val config = config()
        val users = sqliteUsersRepository(config)
        users.add(User("Ada", "ada@example.com", "google-ada", Instant.EPOCH, chatId = "U123"))
        val original = users.findByChatId("U123")!!
        val chat = StubChatAdapter()
        val harness = ChatAdmissionFixture(chat, users, clock)
        val request = command(chat)

        // Act
        val result = harness.runAndWait(request)

        // Assert
        harness.assertAdmitted(result, request)
        val stored = sqliteUsersRepository(config).findByChatId("U123")
        assertEquals(original.copy(lastSeenAt = now), stored)
        assertTrue(stored!!.isMissingChatMetadata)
        assertEquals(listOf("U123"), chat.requestedUsers)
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
        val chat =
            StubChatAdapter(
                mapOf(
                    "U123" to
                        ChatUserDetails("Slack Ada", "different@example.com", "THOME", false, false)
                )
            )
        val harness = ChatAdmissionFixture(chat, users, clock)
        val request = command(chat)

        // Act
        val result = harness.runAndWait(request)

        // Assert
        harness.assertAdmitted(result, request)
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
    }

    @Test
    fun `partial lookup preserves known metadata and remains incomplete`() = runBlocking {
        // Arrange
        val config = config()
        val users = sqliteUsersRepository(config)
        users.add(User("Ada", null, null, Instant.EPOCH, chatId = "U123", isBot = false))
        val original = users.findByChatId("U123")!!
        val chat = StubChatAdapter(mapOf("U123" to ChatUserDetails("Ada", null, "THOME")))
        val harness = ChatAdmissionFixture(chat, users, clock)
        val request = command(chat)

        // Act
        val result = harness.runAndWait(request)

        // Assert
        harness.assertAdmitted(result, request)
        val stored = sqliteUsersRepository(config).findByChatId("U123")
        assertEquals(
            original.copy(chatWorkspaceId = "THOME", chatDetailsUpdatedAt = now, lastSeenAt = now),
            stored,
        )
        assertTrue(stored!!.isMissingChatMetadata)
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
        val chat =
            StubChatAdapter(
                mapOf(
                    "U123" to ChatUserDetails("Slack Ada", "ada@example.com", "THOME", false, false)
                )
            )
        val harness = ChatAdmissionFixture(chat, users, clock)
        val request = command(chat)

        // Act
        val result = harness.runAndWait(request)

        // Assert
        harness.assertAdmitted(result, request)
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
    }

    @Test
    fun `new bot without email is persisted with chat metadata`() = runBlocking {
        // Arrange
        val config = config()
        val users = sqliteUsersRepository(config)
        val chat =
            StubChatAdapter(
                mapOf("U123" to ChatUserDetails("Build bot", null, "TEXTERNAL", true, false))
            )
        val harness = ChatAdmissionFixture(chat, users, clock)
        val request = command(chat)

        // Act
        val result = harness.runAndWait(request)

        // Assert
        harness.assertAdmitted(result, request)
        val user = sqliteUsersRepository(config).findByChatId("U123")
        assertNotNull(user)
        assertNull(user.email)
        assertEquals("TEXTERNAL", user.chatWorkspaceId)
        assertEquals(true, user.isBot)
        assertEquals(false, user.isGuest)
        assertEquals(now, user.chatDetailsUpdatedAt)
    }

    @Test
    fun `authors without emails remain separate users with unknown chat metadata`() = runBlocking {
        // Arrange
        val config = config()
        val users = sqliteUsersRepository(config)
        val chat =
            StubChatAdapter(
                mapOf(
                    "U123" to ChatUserDetails("Ada", null),
                    "U456" to ChatUserDetails("Grace", null),
                )
            )
        val harness = ChatAdmissionFixture(chat, users, clock)
        val thread = ChatConversationId("C123", "1700000000.000")
        val firstRequest = command(chat, message(), thread)
        val secondRequest = command(chat, message("U456").copy(id = "1700000001.000"), thread)
        val first = harness.runAndWait(firstRequest)

        // Act
        val second = harness.runAndWait(secondRequest)

        // Assert
        val enqueued = ReceiveChatMessageUsecase.Result.Enqueued(conversation)
        assertEquals(listOf(enqueued, enqueued), listOf(first, second))
        assertEquals(
            listOf(conversation to firstRequest.event, conversation to secondRequest.event),
            harness.dispatched,
        )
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
    }

    @Test
    fun `missing adapter details leaves user unprovisioned and allows the turn`() = runBlocking {
        // Arrange
        val config = config()
        val users = sqliteUsersRepository(config)
        val chat = StubChatAdapter()
        val harness = turnHarness(config, users, chat) { _, _, _, _ -> completed("I can help") }

        // Act
        val result = harness.usecase.execute(command(chat))
        harness.joinTurns()

        // Assert
        assertEquals(ReceiveChatMessageUsecase.Result.Enqueued(conversation), result)
        assertNull(sqliteUsersRepository(config).findByChatId("U123"))
        assertEquals(listOf("U123"), chat.requestedUsers)
        assertEquals(listOf("I can help"), chat.replies)
        assertEquals(listOf("1700000000.000"), chat.completedEvents.map { it.message.id })
    }

    @Test
    fun `steering messages provision their authors at ingress without duplicate lookup at drain`() =
        runBlocking {
            // Arrange
            val config = config()
            val users = sqliteUsersRepository(config)
            val agentStarted = CompletableDeferred<Unit>()
            val allowDrain = CompletableDeferred<Unit>()
            val chat =
                StubChatAdapter(
                    mapOf(
                        "U123" to ChatUserDetails("Ada", "ada@example.com"),
                        "U456" to ChatUserDetails("Grace", "grace@example.com"),
                    )
                )
            val harness =
                turnHarness(config, users, chat) { _, _, _, steering ->
                    agentStarted.complete(Unit)
                    allowDrain.await()
                    steering.drain()
                    completed("I can help")
                }
            val thread = ChatConversationId("C123", "1700000000.000")

            // Act
            withTimeout(10_000) {
                val first = harness.usecase.execute(command(chat, message(), thread))
                agentStarted.await()
                val second =
                    harness.usecase.execute(
                        command(
                            chat,
                            message("U456", IncomingMessageType.PASSIVE_MESSAGE)
                                .copy(id = "1700000001.000"),
                            thread,
                        )
                    )
                val lookupsBeforeDrain = chat.requestedUsers.toList()
                val graceBeforeDrain = sqliteUsersRepository(config).findByChatId("U456")
                allowDrain.complete(Unit)
                harness.joinTurns()

                // Assert
                val enqueued = ReceiveChatMessageUsecase.Result.Enqueued(conversation)
                assertEquals(listOf(enqueued, enqueued), listOf(first, second))
                assertEquals(listOf("U123", "U456"), lookupsBeforeDrain)
                assertEquals("grace@example.com", graceBeforeDrain?.email)
                assertEquals(listOf("U123", "U456"), chat.requestedUsers)
                val persisted = sqliteUsersRepository(config)
                assertEquals("ada@example.com", persisted.findByChatId("U123")?.email)
                assertEquals("grace@example.com", persisted.findByChatId("U456")?.email)
                assertEquals(now, persisted.findByChatId("U456")?.lastSeenAt)
                assertEquals(listOf("I can help"), chat.replies)
                assertEquals(
                    listOf("1700000000.000", "1700000001.000"),
                    chat.completedEvents.map { it.message.id },
                )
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
            val chat = StubChatAdapter(mapOf("U123" to ChatUserDetails("Ada", "ada@example.com")))
            val harness =
                turnHarness(config, users, chat) { _, _, _, steering ->
                    agentStarted.complete(Unit)
                    allowDrain.await()
                    steering.drain()
                    completed("I can help")
                }
            val thread = ChatConversationId("C123", "1700000000.000")

            // Act
            withTimeout(10_000) {
                val initial = harness.usecase.execute(command(chat, message(), thread))
                agentStarted.await()
                val steeringIds = listOf("1700000001.000", "1700000002.000", "1700000003.000")
                val steered = steeringIds.map { id ->
                    harness.usecase.execute(command(chat, message().copy(id = id), thread))
                }
                val lookupsBeforeDrain = chat.requestedUsers.toList()
                allowDrain.complete(Unit)
                harness.joinTurns()

                // Assert
                val enqueued = ReceiveChatMessageUsecase.Result.Enqueued(conversation)
                assertEquals(
                    listOf(enqueued, enqueued, enqueued, enqueued),
                    listOf(initial) + steered,
                )
                assertEquals(listOf("U123", "U123", "U123", "U123"), lookupsBeforeDrain)
                assertEquals(listOf("U123", "U123", "U123", "U123"), chat.requestedUsers)
                val stored = assertNotNull(sqliteUsersRepository(config).findByChatId("U123"))
                assertEquals("ada@example.com", stored.email)
                assertEquals(now, stored.lastSeenAt)
                assertEquals(listOf("I can help"), chat.replies)
                assertEquals(
                    listOf("1700000000.000") + steeringIds,
                    chat.completedEvents.map { it.message.id },
                )
            }
        }

    private fun ChatAdmissionFixture.assertAdmitted(
        result: ReceiveChatMessageUsecase.Result,
        command: ReceiveChatMessageUsecase.Command,
    ) {
        assertEquals(ReceiveChatMessageUsecase.Result.Enqueued(conversation), result)
        assertEquals(listOf(conversation to command.event), dispatched)
    }

    private fun turnHarness(
        config: AgentConfig,
        users: UsersRepository,
        chat: StubChatAdapter,
        agent: AgentTurnExecutor,
    ): Harness {
        config.botUsername = "UBOT"
        val sessions =
            SessionManager(
                FilesystemConversationStateStore(config, ChatPlatform.SLACK),
                virtualPathsFactory(config, ChatPlatform.SLACK),
                SessionContextCompactor { _, _, _ -> error("Unexpected compaction") },
                ProjectContexts(),
            )
        val participation =
            TurnParticipation(
                config,
                DeterministicParticipationClassifier(),
                ParticipationClassifier { error("Unexpected participation classification") },
            )
        val coordinator =
            TurnCoordinator(
                sessions,
                participation,
                agent,
                StubSkillsCatalog(),
                chat.turnFactory,
            )
        val job = SupervisorJob()
        val usecase =
            ChatIngressFixture(
                SidekickCoroutineScope(CoroutineScope(job)),
                coordinator,
                chat,
                InMemoryChatSessions(),
                InMemoryProjectsRepository(),
                UsersService(users, clock),
                chat.turnFactory,
            )
        return Harness(usecase.receive, job)
    }

    private class Harness(
        val usecase: ReceiveChatMessageUsecase,
        private val job: Job,
    ) {
        suspend fun joinTurns() {
            withTimeout(10_000) { job.children.toList().forEach { it.join() } }
        }
    }

    companion object {
        private fun completed(text: String) =
            TurnExecutionResult.Completed(
                AgentResponse(text),
                AgentStats("normal", AgentUsageStats()),
            )
    }
}
