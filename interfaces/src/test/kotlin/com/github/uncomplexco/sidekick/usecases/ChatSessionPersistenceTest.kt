package com.github.uncomplexco.sidekick.usecases

import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.ResponseMetaInfo
import com.github.uncomplexco.sidekick.adapters.files.FilesystemConversationStateStore
import com.github.uncomplexco.sidekick.adapters.files.LocalWorkspaceFilesystem
import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.agent.AgentResponse
import com.github.uncomplexco.sidekick.application.agent.AgentTurnExecutor
import com.github.uncomplexco.sidekick.application.agent.KoogConfig
import com.github.uncomplexco.sidekick.application.agent.TurnExecutionResult
import com.github.uncomplexco.sidekick.application.agent.koog.ConversationStateChatHistoryProvider
import com.github.uncomplexco.sidekick.application.agent.koog.McpServersRegistry
import com.github.uncomplexco.sidekick.application.agent.koog.QueuedPromptExecutor
import com.github.uncomplexco.sidekick.application.agent.koog.SidekickAgent
import com.github.uncomplexco.sidekick.application.agent.openRouterExecutor
import com.github.uncomplexco.sidekick.application.agent.tools.AgentToolCatalog
import com.github.uncomplexco.sidekick.application.chat.ChannelKind
import com.github.uncomplexco.sidekick.application.chat.ChannelVisibility
import com.github.uncomplexco.sidekick.application.chat.ChatChannelDetails
import com.github.uncomplexco.sidekick.application.chat.ChatConversationId
import com.github.uncomplexco.sidekick.application.chat.ChatConversationKind
import com.github.uncomplexco.sidekick.application.chat.ChatMessage
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.ChatSubscriptions
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageType
import com.github.uncomplexco.sidekick.application.context.ProjectContexts
import com.github.uncomplexco.sidekick.application.context.SessionContextCompactor
import com.github.uncomplexco.sidekick.application.context.SystemPromptBuilder
import com.github.uncomplexco.sidekick.application.context.TurnPromptBuilder
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.conversation.SessionManager
import com.github.uncomplexco.sidekick.application.conversation.SessionMessage
import com.github.uncomplexco.sidekick.application.conversation.SessionMessageRole
import com.github.uncomplexco.sidekick.application.core.Project
import com.github.uncomplexco.sidekick.application.core.Projects
import com.github.uncomplexco.sidekick.application.core.Session
import com.github.uncomplexco.sidekick.application.core.SubscriptionSource
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.application.stats.AgentStats
import com.github.uncomplexco.sidekick.application.stats.AgentUsageStats
import com.github.uncomplexco.sidekick.application.turn.DeterministicParticipationClassifier
import com.github.uncomplexco.sidekick.application.turn.TurnCoordinator
import com.github.uncomplexco.sidekick.application.turn.TurnParticipation
import com.github.uncomplexco.sidekick.application.turn.TurnParticipationDecision
import com.github.uncomplexco.sidekick.application.turn.TurnParticipationReason
import com.github.uncomplexco.sidekick.application.turn.checkpoints.TurnCheckpointPersistence
import com.github.uncomplexco.sidekick.ports.ParticipationClassifier
import com.github.uncomplexco.sidekick.ports.filesystem.WorkspaceFilesystemFactory
import com.github.uncomplexco.sidekick.testing.ChatIngressFixture
import com.github.uncomplexco.sidekick.testing.StubChatAdapter
import com.github.uncomplexco.sidekick.testing.StubSkillsCatalog
import com.github.uncomplexco.sidekick.testing.TaskPersistenceFixture
import com.github.uncomplexco.sidekick.testing.sqliteProjectsRepository
import com.github.uncomplexco.sidekick.testing.usersService
import com.github.uncomplexco.sidekick.testing.virtualPathsFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.Executors
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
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
import org.springframework.dao.DataAccessException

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
        val chat = threadChat(platform)
        val sessionsDuringModelCalls = mutableListOf<List<Session>>()
        val routesDuringModelCalls = mutableListOf<Set<String>>()
        val model =
            QueuedPromptExecutor(Message.Assistant("First answer", ResponseMetaInfo.Empty)) {
                sessionsDuringModelCalls += fixture.persistence.committedSessions()
                routesDuringModelCalls += fixture.subscribedUids()
            }
        val history = spy(ConversationStateChatHistoryProvider(fixture.store))
        val ingress = fixture.koogIngress(chat, model, history)
        val command = firstMention(platform, chat)

        withTimeout(10_000) { ingress.run(command) }

        val session = fixture.persistence.committedSessions().single()
        assertEquals("channel:thread", session.uid)
        assertEquals(assertNotNull(fixture.projects.getByUid("channel").id), session.projectId)
        assertEquals(listOf(session), sessionsDuringModelCalls.single())
        assertEquals(setOf("channel:thread"), routesDuringModelCalls.single())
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
        val chat = threadChat(platform)
        val sessionsDuringModelCalls = mutableListOf<List<Session>>()
        val model =
            QueuedPromptExecutor(
                Message.Assistant("First answer", ResponseMetaInfo.Empty),
                Message.Assistant("Second answer", ResponseMetaInfo.Empty),
                beforeResponse = {
                    sessionsDuringModelCalls += fixture.persistence.committedSessions()
                },
            )
        val ingress = fixture.koogIngress(chat, model)
        withTimeout(10_000) { ingress.run(firstMention(platform, chat)) }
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

        withTimeout(10_000) { ingress.run(followUp) }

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

    @ParameterizedTest(name = "{0}")
    @MethodSource("firstTurnUidCases")
    fun `first turn preserves the project source and history identities`(
        @Suppress("UNUSED_PARAMETER") scenario: String,
        conversation: ChatConversationId,
        messageType: IncomingMessageType,
        expectedProjectUid: String,
        expectedUid: String,
        expectedSource: SubscriptionSource,
        expectedFolder: String,
    ) = runBlocking {
        val fixture = Fixture(dir, conversation.platform)
        val chat =
            StubChatAdapter(
                platform = conversation.platform,
                channels = mapOf(conversation.channelId to channelDetails),
            )
        val sessionsDuringModelCalls = mutableListOf<List<Session>>()
        val model =
            QueuedPromptExecutor(Message.Assistant("First answer", ResponseMetaInfo.Empty)) {
                sessionsDuringModelCalls += fixture.persistence.committedSessions()
            }
        val history = spy(ConversationStateChatHistoryProvider(fixture.store))
        val ingress = fixture.koogIngress(chat, model, history)
        val command =
            incoming(
                conversation,
                IncomingMessage("message", 1, author, "What happened?", messageType),
                chat,
            )

        withTimeout(10_000) { ingress.run(command) }

        val session = fixture.persistence.committedSessions().single()
        val project = fixture.projects.getByUid(expectedProjectUid)
        assertEquals(expectedUid, session.uid)
        assertEquals(expectedProjectUid, project.uid)
        assertEquals(conversation.channelId, project.externalRefId)
        assertEquals(1L, project.id)
        assertEquals(1L, session.projectId)
        assertEquals(listOf(session), sessionsDuringModelCalls.single())
        assertEquals(
            setOf(expectedUid),
            fixture.persistence.subscriptions.findSessionUids(expectedSource),
        )
        verify(history, atLeastOnce()).load(expectedUid)
        assertTrue(Files.isRegularFile(dir.resolve("$expectedFolder/messages.jsonl")))
        assertTrue(Files.isRegularFile(dir.resolve("$expectedFolder/koog.jsonl")))
        assertEquals(listOf("First answer"), chat.replies)
    }

    @Test
    fun `a Slack DM root leaves the legacy channel-wide session and its history untouched`() =
        runBlocking {
            val fixture = Fixture(dir, ChatPlatform.SLACK)
            val chat = StubChatAdapter(channels = mapOf("D123" to channelDetails))
            val project = assertNotNull(fixture.projects.findOrDiscover("D123", chat))
            val legacy = fixture.persistence.sessions.insert("D123:", project.id, Instant.EPOCH)
            val legacySource = SubscriptionSource("slack:Thread", legacy.uid)
            fixture.persistence.subscriptions.subscribe(legacy.uid, legacySource)
            val legacyFolder =
                Files.createDirectories(dir.resolve("state/slack/channels/D123/session"))
            val messagesFile = legacyFolder.resolve("messages.jsonl")
            val koogFile = legacyFolder.resolve("koog.jsonl")
            val legacyTranscript = "Legacy transcript"
            val legacyReply = "Legacy reply"
            val messagesJson =
                """{"id":"old","role":"USER","text":"$legacyTranscript","createdAtMs":1}""" + "\n"
            val koogMessage: Message = Message.Assistant(legacyReply, ResponseMetaInfo.Empty)
            val koogJson = Json.encodeToString(koogMessage) + "\n"
            Files.writeString(messagesFile, messagesJson)
            Files.writeString(koogFile, koogJson)
            val model = QueuedPromptExecutor(Message.Assistant("Answer", ResponseMetaInfo.Empty))
            val ingress = fixture.koogIngress(chat, model)
            val command =
                incoming(
                    ChatConversationId("D123"),
                    IncomingMessage(
                        "root",
                        2,
                        author,
                        "New request",
                        IncomingMessageType.ASSISTANT_MESSAGE,
                    ),
                    chat,
                )

            val result = withTimeout(10_000) { ingress.run(command) }

            val rootSession = ConversationId("D123", "root")
            assertEquals(ReceiveChatMessageUsecase.Result.Enqueued(rootSession), result)
            val committed = fixture.persistence.committedSessions()
            assertEquals(listOf("D123:", "D123:root"), committed.map { it.uid })
            assertEquals(legacy, committed.first())
            val committedProjectId = assertNotNull(fixture.projects.getByUid("D123").id)
            assertEquals(
                listOf(committedProjectId, committedProjectId),
                committed.map { it.projectId },
            )
            assertEquals(
                setOf("D123:root"),
                fixture.persistence.subscriptions.findSessionUids(
                    SubscriptionSource("slack:Thread", "D123:root")
                ),
            )
            assertEquals(
                setOf(legacy.uid),
                fixture.persistence.subscriptions.findSessionUids(legacySource),
            )
            assertEquals(messagesJson, Files.readString(messagesFile))
            assertEquals(koogJson, Files.readString(koogFile))
            assertEquals(listOf("root"), fixture.userMessageIds(rootSession))
            assertEquals(listOf("Answer"), chat.replies)
            val promptMessages = model.prompts.single().messages
            assertContains(promptMessages.last().textContent(), "New request")
            assertFalse(promptMessages.any { legacyTranscript in it.textContent() })
            assertFalse(promptMessages.any { legacyReply in it.textContent() })
        }

    @ParameterizedTest(name = "{0} uninvited passive input")
    @EnumSource(ChatPlatform::class)
    fun `ignored chat input leaves no committed session`(platform: ChatPlatform) = runBlocking {
        val fixture = Fixture(dir, platform)
        val chat = StubChatAdapter(platform = platform)
        val ingress =
            fixture.ingress(
                chat,
                AgentTurnExecutor { _, _, _, _ -> fail("Ignored input reached the agent") },
            )
        val command =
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

        val result = withTimeout(10_000) { ingress.run(command) }

        assertEquals(ReceiveChatMessageUsecase.Result.Ignored, result)
        assertTrue(fixture.persistence.committedSessions().isEmpty())
        assertFalse(fixture.store.exists(ConversationId("channel", "unknown-thread")))
        assertNull(fixture.committedProject())
        assertTrue(chat.requestedProjects.isEmpty())
        assertTrue(chat.replies.isEmpty())
    }

    @ParameterizedTest(name = "{0} legacy history without a SQL subscription")
    @EnumSource(ChatPlatform::class)
    fun `legacy subscribed history does not admit a passive message`(platform: ChatPlatform) =
        runBlocking {
            val fixture = Fixture(dir, platform)
            fixture.recordLegacyHistory()
            val project = fixture.recordProject()
            val original =
                fixture.persistence.sessions.insert("channel:thread", project.id, Instant.EPOCH)
            val chat = StubChatAdapter(platform = platform)
            val ingress =
                fixture.ingress(chat, AgentTurnExecutor { _, _, _, _ -> fail("Passive input ran") })

            val result = ingress.run(threadInput(platform, chat, "passive", "What happened next?"))

            assertEquals(ReceiveChatMessageUsecase.Result.Ignored, result)
            assertTrue(fixture.subscribedUids().isEmpty())
            assertEquals(listOf(original), fixture.persistence.committedSessions())
            assertEquals(listOf("legacy"), fixture.userMessageIds(thread))
            assertTrue(chat.replies.isEmpty())
        }

    @ParameterizedTest(name = "{0} explicit mention in a legacy session")
    @EnumSource(ChatPlatform::class)
    fun `an explicit mention adds a route to the existing legacy history`(platform: ChatPlatform) =
        runBlocking {
            val fixture = Fixture(dir, platform)
            fixture.recordLegacyHistory()
            val chat = threadChat(platform)
            val ingress =
                fixture.ingress(
                    chat,
                    AgentTurnExecutor { turn, _, _, _ ->
                        assertEquals(
                            listOf("legacy"),
                            turn.context.conversation.history.messages.map { it.id },
                        )
                        answer("Answer")
                    },
                )

            ingress.run(firstMention(platform, chat))

            assertEquals("channel:thread", fixture.persistence.committedSessions().single().uid)
            assertEquals(
                assertNotNull(fixture.committedProject()).id,
                fixture.persistence.committedSessions().single().projectId,
            )
            assertEquals(setOf("channel:thread"), fixture.subscribedUids())
            assertEquals(listOf("legacy", "mention"), fixture.userMessageIds(thread))
            assertEquals(listOf("channel"), chat.requestedProjects)
            assertTrue(chat.historyRequests.isEmpty())
            assertEquals(listOf("Answer"), chat.replies)
        }

    @ParameterizedTest(name = "{0} unsubscribes from one source")
    @EnumSource(ChatPlatform::class)
    fun `unsubscribe deletes the route and passive messages are ignored afterward`(
        platform: ChatPlatform
    ) = runBlocking {
        val fixture = Fixture(dir, platform)
        val chat =
            StubChatAdapter(platform = platform, channels = mapOf("channel" to channelDetails))
        val ingress = fixture.replyingIngress(chat)
        ingress.run(firstMention(platform, chat))
        val original = fixture.persistence.committedSessions().single()
        val otherSource = SubscriptionSource("test:Other", "other")
        fixture.persistence.subscriptions.subscribe(original.uid, otherSource)

        val unsubscribed =
            ingress.run(
                threadInput(
                    platform,
                    chat,
                    "stop",
                    "<@UBOT> unsubscribe",
                    IncomingMessageType.EXPLICIT_MENTION,
                )
            )
        val ignored = ingress.run(threadInput(platform, chat, "ignored", "What happened next?"))

        assertEquals(ReceiveChatMessageUsecase.Result.Unsubscribed, unsubscribed)
        assertEquals(ReceiveChatMessageUsecase.Result.Ignored, ignored)
        assertTrue(fixture.subscribedUids().isEmpty())
        assertEquals(
            setOf(original.uid),
            fixture.persistence.subscriptions.findSessionUids(otherSource),
        )
        assertEquals(listOf(original), fixture.persistence.committedSessions())
        assertEquals(listOf("mention"), fixture.userMessageIds(thread))
        assertEquals(listOf("Answer", "Unsubscribed. Mention me to resume"), chat.replies)
    }

    @ParameterizedTest(name = "{0} resumes a deleted route")
    @EnumSource(ChatPlatform::class)
    fun `explicit mention resumes the same session and history`(platform: ChatPlatform) =
        runBlocking {
            val fixture = Fixture(dir, platform)
            val chat =
                StubChatAdapter(platform = platform, channels = mapOf("channel" to channelDetails))
            val initial = fixture.replyingIngress(chat)
            initial.run(firstMention(platform, chat))
            val original = fixture.persistence.committedSessions().single()
            initial.run(
                threadInput(
                    platform,
                    chat,
                    "stop",
                    "<@UBOT> unsubscribe",
                    IncomingMessageType.EXPLICIT_MENTION,
                )
            )
            val resume =
                fixture.ingress(
                    chat,
                    AgentTurnExecutor { turn, _, _, _ ->
                        val history = turn.context.conversation.history.messages
                        assertEquals(listOf("mention", "reply"), history.map { it.id })
                        answer("Resumed")
                    },
                )

            resume.run(
                threadInput(
                    platform,
                    chat,
                    "resume",
                    "Continue",
                    IncomingMessageType.EXPLICIT_MENTION,
                )
            )

            assertEquals(listOf(original), fixture.persistence.committedSessions())
            assertEquals(setOf(original.uid), fixture.subscribedUids())
            assertEquals(listOf("mention", "resume"), fixture.userMessageIds(thread))
            assertEquals(listOf(thread), chat.historyRequests)
            assertEquals(
                listOf("Answer", "Unsubscribed. Mention me to resume", "Resumed"),
                chat.replies,
            )
        }

    @ParameterizedTest(name = "{0} preserves pre-existing SQLite rows and JSONL history")
    @MethodSource("existingHistoryCases")
    fun `unsubscribe and resubscribe use the original persisted identities and files`(
        platform: ChatPlatform,
        folder: String,
        source: SubscriptionSource,
    ) = runBlocking {
        val fixture = Fixture(dir, platform)
        val project = fixture.recordProject()
        val session = fixture.persistence.sessions.insert("channel:thread", 1L, Instant.EPOCH)
        fixture.persistence.subscriptions.subscribe("channel:thread", source)
        val otherSource = SubscriptionSource("event:Issue", "42")
        fixture.persistence.subscriptions.subscribe("channel:thread", otherSource)
        val historyFolder = Files.createDirectories(dir.resolve(folder))
        val messagesPath = historyFolder.resolve("messages.jsonl")
        val koogPath = historyFolder.resolve("koog.jsonl")
        Files.writeString(
            messagesPath,
            """{"id":"legacy","role":"USER","text":"Pre-existing transcript","createdAtMs":1}""" +
                "\n",
        )
        val koogMessage: Message =
            Message.Assistant("Pre-existing Koog reply", ResponseMetaInfo.Empty, id = "koog-old")
        Files.writeString(koogPath, Json.encodeToString(koogMessage) + "\n")
        val fileJson = Json { ignoreUnknownKeys = true }
        val chat =
            StubChatAdapter(
                platform = platform,
                channelLookup = { error("Existing project was looked up") },
            )
        val priorTranscripts = mutableListOf<List<String>>()
        val priorKoogHistories = mutableListOf<List<Message>>()
        val ingress =
            fixture.ingress(
                chat,
                AgentTurnExecutor { turn, _, _, _ ->
                    priorTranscripts += turn.context.conversation.history.messages.map { it.text }
                    priorKoogHistories +=
                        ConversationStateChatHistoryProvider(fixture.store)
                            .load(turn.context.conversation.conversationId.lockKey())
                    answer("Resumed")
                },
            )

        ingress.run(
            threadInput(
                platform,
                chat,
                "unsubscribe",
                "<@UBOT> unsubscribe",
                IncomingMessageType.EXPLICIT_MENTION,
            )
        )
        val unsubscribedUids = fixture.persistence.subscriptions.findSessionUids(source)
        val unsubscribedProject = fixture.committedProject()
        val unsubscribedSessions = fixture.persistence.committedSessions()
        val unsubscribedOtherUids = fixture.persistence.subscriptions.findSessionUids(otherSource)
        val unsubscribedMessages = Files.readString(messagesPath)
        val unsubscribedKoogHistory =
            Files.readAllLines(koogPath).map { fileJson.decodeFromString<Message>(it) }
        ingress.run(
            threadInput(platform, chat, "resume", "Continue", IncomingMessageType.EXPLICIT_MENTION)
        )

        assertEquals(1L, project.id)
        assertEquals(Session(1L, "channel:thread", 1L, Instant.EPOCH), session)
        assertEquals(emptySet(), unsubscribedUids)
        assertEquals(project, unsubscribedProject)
        assertEquals(listOf(session), unsubscribedSessions)
        assertEquals(setOf("channel:thread"), unsubscribedOtherUids)
        assertContains(unsubscribedMessages, "Pre-existing transcript")
        assertEquals(listOf(koogMessage), unsubscribedKoogHistory)
        assertEquals(project, fixture.committedProject())
        assertEquals(listOf(session), fixture.persistence.committedSessions())
        assertEquals(
            setOf("channel:thread"),
            fixture.persistence.subscriptions.findSessionUids(source),
        )
        assertEquals(
            setOf("channel:thread"),
            fixture.persistence.subscriptions.findSessionUids(otherSource),
        )
        assertContains(Files.readString(messagesPath), "Pre-existing transcript")
        assertEquals(
            listOf(koogMessage),
            Files.readAllLines(koogPath).map { fileJson.decodeFromString<Message>(it) },
        )
        assertEquals(listOf(listOf("Pre-existing transcript")), priorTranscripts)
        assertEquals(listOf(listOf(koogMessage)), priorKoogHistories)
        assertEquals(listOf("Unsubscribed. Mention me to resume", "Resumed"), chat.replies)
        assertTrue(chat.historyRequests.isEmpty())
    }

    @Test
    fun `explicit unsubscribe removes the route to the stored session UID`() = runBlocking {
        val fixture = Fixture(dir, ChatPlatform.DISCORD)
        val project = fixture.recordProject()
        val original =
            fixture.persistence.sessions.insert(
                "channel:original-thread",
                project.id,
                Instant.EPOCH,
            )
        fixture.persistence.subscriptions.subscribe("channel:original-thread", fixture.threadSource)
        val chat = StubChatAdapter(platform = ChatPlatform.DISCORD)

        val result =
            fixture
                .replyingIngress(chat)
                .run(
                    threadInput(
                        ChatPlatform.DISCORD,
                        chat,
                        "stop",
                        "<@UBOT> unsubscribe",
                        IncomingMessageType.EXPLICIT_MENTION,
                    )
                )

        assertEquals(ReceiveChatMessageUsecase.Result.Unsubscribed, result)
        assertEquals(listOf(original), fixture.persistence.committedSessions())
        assertEquals(emptySet(), fixture.subscribedUids())
        assertFalse(fixture.store.exists(ConversationId("channel", "original-thread")))
        assertEquals(listOf("Unsubscribed. Mention me to resume"), chat.replies)
    }

    @ParameterizedTest(name = "{0} subscription failure")
    @EnumSource(ChatPlatform::class)
    fun `a failed subscription rolls back the newly inserted session`(platform: ChatPlatform) =
        runBlocking {
            val fixture = Fixture(dir, platform)
            val chat = threadChat(platform)
            val otherProject = fixture.recordProject("other")
            val original =
                fixture.persistence.sessions.insert("other:thread", otherProject.id, Instant.EPOCH)
            fixture.persistence.subscriptions.subscribe(original.uid, fixture.threadSource)
            val ingress = fixture.replyingIngress(chat)

            assertFailsWith<DataAccessException> { ingress.run(firstMention(platform, chat)) }

            assertEquals(listOf(original), fixture.persistence.committedSessions())
            assertEquals(setOf(original.uid), fixture.subscribedUids())
            assertEquals("support", assertNotNull(fixture.committedProject()).name)
            assertFalse(fixture.store.exists(thread))
            assertTrue(chat.replies.isEmpty())
        }

    @Test
    fun `existing project without session history is authoritative for a new session`() =
        runBlocking {
            val fixture = Fixture(dir, ChatPlatform.SLACK)
            val existing = fixture.recordProject()
            val chat = StubChatAdapter(channelLookup = { error("Existing project was looked up") })

            fixture.replyingIngress(chat).run(firstMention(ChatPlatform.SLACK, chat))

            assertEquals(existing, fixture.committedProject())
            assertEquals(existing.id, fixture.persistence.committedSessions().single().projectId)
            assertEquals(setOf("channel:thread"), fixture.subscribedUids())
            assertEquals(listOf("Answer"), chat.replies)
        }

    @Test
    fun `missing channel details leave no project or session and do not run the turn`() =
        runBlocking {
            val fixture = Fixture(dir, ChatPlatform.SLACK)
            val chat = StubChatAdapter(channels = emptyMap())
            val ingress =
                fixture.ingress(chat, AgentTurnExecutor { _, _, _, _ -> fail("Discovery failed") })

            val result = ingress.run(firstMention(ChatPlatform.SLACK, chat))

            assertEquals(ReceiveChatMessageUsecase.Result.ProjectDiscoveryFailed, result)
            assertEquals(listOf("channel"), chat.requestedProjects)
            assertNull(fixture.committedProject())
            assertTrue(fixture.persistence.committedSessions().isEmpty())
            assertTrue(fixture.subscribedUids().isEmpty())
            assertFalse(fixture.store.exists(thread))
            assertTrue(chat.requestedUsers.isEmpty())
            assertTrue(chat.replies.isEmpty())
        }

    @Test
    fun `a later message retries missing channel details and creates a session for the project`() =
        runBlocking {
            val fixture = Fixture(dir, ChatPlatform.SLACK)
            val channelLookups = ArrayDeque(listOf(null, channelDetails))
            val chat = StubChatAdapter(channelLookup = { channelLookups.removeFirst() })
            val ingress = fixture.replyingIngress(chat)
            val failed = ingress.run(firstMention(ChatPlatform.SLACK, chat))
            val projectAfterFailure = fixture.committedProject()
            val sessionsAfterFailure = fixture.persistence.committedSessions()
            val routesAfterFailure = fixture.subscribedUids()

            val retry =
                ingress.run(
                    threadInput(
                        ChatPlatform.SLACK,
                        chat,
                        "retry",
                        "Continue",
                        IncomingMessageType.EXPLICIT_MENTION,
                    )
                )

            assertEquals(ReceiveChatMessageUsecase.Result.ProjectDiscoveryFailed, failed)
            assertNull(projectAfterFailure)
            assertTrue(sessionsAfterFailure.isEmpty())
            assertTrue(routesAfterFailure.isEmpty())
            assertEquals(ReceiveChatMessageUsecase.Result.Enqueued(thread), retry)
            assertEquals(listOf("channel", "channel"), chat.requestedProjects)
            val project = assertNotNull(fixture.committedProject())
            val session = fixture.persistence.committedSessions().single()
            assertEquals("support", project.name)
            assertEquals("channel:thread", session.uid)
            assertEquals(assertNotNull(project.id), session.projectId)
            assertEquals(setOf("channel:thread"), fixture.subscribedUids())
            assertEquals(listOf("retry"), fixture.userMessageIds(thread))
            assertEquals(listOf("Answer"), chat.replies)
        }

    @Test
    fun `throwing discovery leaves the next turn free to discover and subscribe`() = runBlocking {
        val fixture = Fixture(dir, ChatPlatform.SLACK)
        val channelLookups =
            ArrayDeque<() -> ChatChannelDetails>(
                listOf({ error("lookup failed") }, { channelDetails })
            )
        val chat = StubChatAdapter(channelLookup = { channelLookups.removeFirst()() })
        val ingress = fixture.replyingIngress(chat)
        val error =
            assertFailsWith<IllegalStateException> {
                ingress.run(firstMention(ChatPlatform.SLACK, chat))
            }
        val afterFailure = fixture.committedProject()
        val sessionsAfterFailure = fixture.persistence.committedSessions()
        val routesAfterFailure = fixture.subscribedUids()
        val historyAfterFailure = fixture.store.exists(thread)

        ingress.run(firstMention(ChatPlatform.SLACK, chat))

        assertEquals("lookup failed", error.message)
        assertNull(afterFailure)
        assertTrue(sessionsAfterFailure.isEmpty())
        assertTrue(routesAfterFailure.isEmpty())
        assertFalse(historyAfterFailure)
        assertEquals(listOf("channel", "channel"), chat.requestedProjects)
        assertEquals(
            assertNotNull(fixture.committedProject()).id,
            fixture.persistence.committedSessions().single().projectId,
        )
        assertEquals(setOf("channel:thread"), fixture.subscribedUids())
        assertEquals(listOf("Answer"), chat.replies)
    }

    private fun threadChat(platform: ChatPlatform = ChatPlatform.SLACK) =
        StubChatAdapter(
            platform = platform,
            channels = mapOf("channel" to channelDetails),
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
                ),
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
    ) = ReceiveChatMessageUsecase.Command(chatId, message, chat)

    private fun threadInput(
        platform: ChatPlatform,
        chat: StubChatAdapter,
        id: String,
        text: String,
        type: IncomingMessageType = IncomingMessageType.PASSIVE_MESSAGE,
    ) =
        incoming(
            ChatConversationId("channel", "thread", platform),
            IncomingMessage(id, 3, author, text, type),
            chat,
        )

    private class IngressRunner(
        private val usecase: ReceiveChatMessageUsecase,
        private val scopeJob: kotlinx.coroutines.CompletableJob,
    ) {
        suspend fun run(
            command: ReceiveChatMessageUsecase.Command
        ): ReceiveChatMessageUsecase.Result {
            val result = usecase.execute(command)
            scopeJob.children.toList().forEach { it.join() }
            return result
        }
    }

    private class Fixture(dir: Path, private val platform: ChatPlatform) {
        private val config =
            AgentConfig("Sidekick", dir.resolve("state").toString(), dir.toString()).also {
                it.botUsername = "UBOT"
            }
        val store = FilesystemConversationStateStore(config, platform)
        val persistence = TaskPersistenceFixture(config)
        val projects = Projects(persistence.projects, platform)
        val threadSource =
            when (platform) {
                ChatPlatform.SLACK -> SubscriptionSource("slack:Thread", "channel:thread")
                ChatPlatform.DISCORD -> SubscriptionSource("discord:Thread", "thread")
            }

        fun subscribedUids() = persistence.subscriptions.findSessionUids(threadSource)

        fun committedProject() = sqliteProjectsRepository(config).findByUid("channel")

        fun recordProject(channelId: String = "channel"): Project {
            persistence.projects.addIfAbsent(
                Project(channelId, platform, "Existing", channelId, Instant.EPOCH)
            )
            return assertNotNull(persistence.projects.findByUid(channelId))
        }

        fun recordLegacyHistory() {
            val id = ConversationId("channel", "thread")
            val state = store.load(id)
            state.messages +=
                SessionMessage("legacy", SessionMessageRole.USER, text = "old", createdAtMs = 1)
            store.save(id, state)
            val settings =
                config
                    .stateDirectoryPath()
                    .resolve(
                        "${platform.name.lowercase()}/channels/channel/threads/thread/settings.json"
                    )
            Files.writeString(settings, """{"intelligenceLevel":"NORMAL","subscribed":true}""")
        }

        fun replyingIngress(chat: StubChatAdapter) =
            ingress(chat, AgentTurnExecutor { _, _, _, _ -> answer("Answer") })

        fun userMessageIds(conversation: ConversationId) =
            store
                .load(conversation)
                .messages
                .filter { it.role == SessionMessageRole.USER }
                .map { it.id }

        fun koogIngress(
            chat: StubChatAdapter,
            model: QueuedPromptExecutor,
            history: ConversationStateChatHistoryProvider =
                ConversationStateChatHistoryProvider(store),
        ): IngressRunner {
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
            return ingress(
                chat,
                AgentTurnExecutor { turn, adapter, chatTurn, steering ->
                    Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
                        withContext(dispatcher) {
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
                                    agent.execute(turn, adapter, chatTurn, steering)
                                }
                        }
                    }
                },
            )
        }

        fun ingress(chat: StubChatAdapter, agent: AgentTurnExecutor): IngressRunner {
            val manager =
                SessionManager(
                    store,
                    virtualPathsFactory(config, platform),
                    SessionContextCompactor { _, _, _ -> error("Unexpected compaction") },
                    ProjectContexts(),
                )
            val coordinator =
                TurnCoordinator(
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
                )
            val job = SupervisorJob()
            val usecase =
                ChatIngressFixture(
                    SidekickCoroutineScope(CoroutineScope(job)),
                    coordinator,
                    chat,
                    ChatSubscriptions(
                        persistence.sessions,
                        persistence.subscriptions,
                        persistence.transactions,
                    ),
                    persistence.projects,
                    usersService(),
                    persistence.sessions,
                    persistence.inbox,
                )
            return IngressRunner(usecase.receive, job)
        }
    }

    companion object {
        private val channelDetails =
            ChatChannelDetails(ChannelVisibility.PRIVATE, ChannelKind.CHANNEL, name = "support")

        private fun answer(text: String) =
            TurnExecutionResult.Completed(
                AgentResponse(text),
                AgentStats("normal", AgentUsageStats()),
            )

        @JvmStatic
        fun firstTurnUidCases() =
            listOf(
                Arguments.of(
                    "Slack root",
                    ChatConversationId("root-channel"),
                    IncomingMessageType.EXPLICIT_MENTION,
                    "root-channel",
                    "root-channel:message",
                    SubscriptionSource("slack:Thread", "root-channel:message"),
                    "state/slack/channels/root-channel/threads/message",
                ),
                Arguments.of(
                    "Discord root",
                    ChatConversationId("root-channel", platform = ChatPlatform.DISCORD),
                    IncomingMessageType.EXPLICIT_MENTION,
                    "root-channel",
                    "root-channel:message",
                    SubscriptionSource("discord:Thread", "message"),
                    "state/discord/channels/root-channel/threads/message",
                ),
                Arguments.of(
                    "Slack thread with a sanitized project and path",
                    ChatConversationId("channel+name", "1700000000.000001"),
                    IncomingMessageType.EXPLICIT_MENTION,
                    "channel_name",
                    "channel+name:1700000000.000001",
                    SubscriptionSource("slack:Thread", "channel+name:1700000000.000001"),
                    "state/slack/channels/channel_name/threads/1700000000.000001",
                ),
                Arguments.of(
                    "Discord thread",
                    ChatConversationId("100", "200", ChatPlatform.DISCORD),
                    IncomingMessageType.EXPLICIT_MENTION,
                    "100",
                    "100:200",
                    SubscriptionSource("discord:Thread", "200"),
                    "state/discord/channels/100/threads/200",
                ),
                Arguments.of(
                    "Discord DM",
                    ChatConversationId(
                        "dm-channel",
                        platform = ChatPlatform.DISCORD,
                        kind = ChatConversationKind.DIRECT_MESSAGE,
                    ),
                    IncomingMessageType.ASSISTANT_MESSAGE,
                    "dm-channel",
                    "dm-channel:",
                    SubscriptionSource("discord:DM", "dm-channel"),
                    "state/discord/channels/dm-channel/session",
                ),
                Arguments.of(
                    "Slack DM root",
                    ChatConversationId("D123"),
                    IncomingMessageType.ASSISTANT_MESSAGE,
                    "D123",
                    "D123:message",
                    SubscriptionSource("slack:Thread", "D123:message"),
                    "state/slack/channels/D123/threads/message",
                ),
                Arguments.of(
                    "Slack assistant DM thread",
                    ChatConversationId("D123", "1700000000.000001"),
                    IncomingMessageType.ASSISTANT_MESSAGE,
                    "D123",
                    "D123:1700000000.000001",
                    SubscriptionSource("slack:Thread", "D123:1700000000.000001"),
                    "state/slack/channels/D123/threads/1700000000.000001",
                ),
            )

        @JvmStatic
        fun existingHistoryCases() =
            listOf(
                Arguments.of(
                    ChatPlatform.SLACK,
                    "state/slack/channels/channel/threads/thread",
                    SubscriptionSource("slack:Thread", "channel:thread"),
                ),
                Arguments.of(
                    ChatPlatform.DISCORD,
                    "state/discord/channels/channel/threads/thread",
                    SubscriptionSource("discord:Thread", "thread"),
                ),
            )
    }
}
