package com.github.uncomplexco.sidekick.adapters.discord

import com.github.uncomplexco.sidekick.adapters.ChatFileIngestor
import com.github.uncomplexco.sidekick.adapters.files.FilesystemConversationStateStore
import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.agent.AgentResponse
import com.github.uncomplexco.sidekick.application.agent.AgentSteering
import com.github.uncomplexco.sidekick.application.agent.AgentTurnExecutor
import com.github.uncomplexco.sidekick.application.agent.TurnExecutionResult
import com.github.uncomplexco.sidekick.application.chat.ChannelKind
import com.github.uncomplexco.sidekick.application.chat.ChannelVisibility
import com.github.uncomplexco.sidekick.application.chat.ChatChannelDetails
import com.github.uncomplexco.sidekick.application.chat.ChatConversationId
import com.github.uncomplexco.sidekick.application.chat.ChatConversationKind
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.DiscordChannelHistoryMessage
import com.github.uncomplexco.sidekick.application.chat.IncomingChatFile
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageQueue
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageType
import com.github.uncomplexco.sidekick.application.context.ProjectContexts
import com.github.uncomplexco.sidekick.application.context.SessionContextCompactor
import com.github.uncomplexco.sidekick.application.context.SystemPromptBuilder
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.conversation.SessionManager
import com.github.uncomplexco.sidekick.application.conversation.SessionMessageRole
import com.github.uncomplexco.sidekick.application.core.ProjectType
import com.github.uncomplexco.sidekick.application.core.Projects
import com.github.uncomplexco.sidekick.application.core.SubscriptionSource
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.application.stats.AgentStats
import com.github.uncomplexco.sidekick.application.stats.AgentUsageStats
import com.github.uncomplexco.sidekick.application.stats.TurnStats
import com.github.uncomplexco.sidekick.application.turn.DeterministicParticipationClassifier
import com.github.uncomplexco.sidekick.application.turn.LlmParticipationClassifier
import com.github.uncomplexco.sidekick.application.turn.RecordedTurn
import com.github.uncomplexco.sidekick.application.turn.ResponseMetadata
import com.github.uncomplexco.sidekick.application.turn.TurnCoordinator
import com.github.uncomplexco.sidekick.application.turn.TurnParticipation
import com.github.uncomplexco.sidekick.application.turn.TurnParticipationDecision
import com.github.uncomplexco.sidekick.application.turn.TurnParticipationReason
import com.github.uncomplexco.sidekick.application.utils.ImageSummarizer
import com.github.uncomplexco.sidekick.ports.ParticipationClassifier
import com.github.uncomplexco.sidekick.testing.InMemoryChatSessions
import com.github.uncomplexco.sidekick.testing.InMemoryIncomingMessagesRepository
import com.github.uncomplexco.sidekick.testing.InMemoryProjectsRepository
import com.github.uncomplexco.sidekick.testing.StubSkillsCatalog
import com.github.uncomplexco.sidekick.testing.sqliteProjectsRepository
import com.github.uncomplexco.sidekick.testing.usersService
import com.github.uncomplexco.sidekick.testing.virtualPathsFactory
import com.github.uncomplexco.sidekick.usecases.ReceiveChatMessageUsecase
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.entities.Guild
import net.dv8tion.jda.api.entities.Message
import net.dv8tion.jda.api.entities.SelfUser
import net.dv8tion.jda.api.entities.User
import net.dv8tion.jda.api.entities.channel.ChannelType
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel
import net.dv8tion.jda.api.entities.channel.unions.GuildMessageChannelUnion
import net.dv8tion.jda.api.entities.channel.unions.MessageChannelUnion
import net.dv8tion.jda.api.events.message.MessageReceivedEvent
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.mockito.Mockito.withSettings

class DiscordAdapterTest {
    @TempDir lateinit var dir: Path
    private val runtimeScope = SidekickCoroutineScope()

    @AfterEach fun closeScope() = runtimeScope.close()

    private val fileIngestor by lazy {
        ChatFileIngestor(
            virtualPathsFactory(
                AgentConfig("Sidekick", dir.toString(), dir.resolve("workspace").toString()),
                ChatPlatform.DISCORD,
            ),
            mock(ImageSummarizer::class.java),
        )
    }

    @Test
    fun `ingress adapter publishes and edits todo messages through the supplied reply target`() =
        runBlocking {
            // Arrange
            val api = RecordingDiscordMessages()
            val ingress =
                DiscordIngress(fileIngestor, runtimeScope) { _, _, chat ->
                    chat.lifecycle.begin()
                    chat.lifecycle.reportStatus("Pending", "todos")
                    chat.lifecycle.reportStatus("Completed", "todos")
                    chat.delivery.deliver(AgentResponse("Done"))
                    chat.lifecycle.end()
                }

            // Act
            ingress.receive(
                message = message(),
                botUsername = "999",
                send = api::send,
                updateReaction = { _, _, _ -> },
                startTyping = { AutoCloseable {} },
                loadChannelHistory = { _, _ -> error("History should not be loaded") },
                loadThreadHistory = { _, _, _ -> error("History should not be loaded") },
                upload = { error("No attachments expected") },
                edit = api::edit,
            )

            // Assert
            assertEquals(mapOf("message-1" to "Completed", "message-2" to "Done"), api.messages)
            assertEquals(listOf("message-1" to "Completed"), api.edits)
        }

    @Test
    fun `ingress maps one text dm with real ids`() = runBlocking {
        val received = mutableListOf<Pair<ChatConversationId, IncomingMessage>>()
        val ingress =
            DiscordIngress(fileIngestor, runtimeScope) { conversationId, message, _ ->
                received += conversationId to message
            }

        ingress.receive(message(), "999", ::sent)

        val (conversation, incoming) = received.single()
        assertEquals("123456789012345678", conversation.channelId)
        assertEquals(ChatPlatform.DISCORD, conversation.platform)
        assertEquals(ChatConversationKind.DIRECT_MESSAGE, conversation.kind)
        assertEquals(null, conversation.threadId)
        assertEquals("234567890123456789", incoming.id)
        assertEquals("345678901234567890", incoming.sender.username)
        assertEquals("hello", incoming.text)
        assertEquals(IncomingMessageType.ASSISTANT_MESSAGE, incoming.type)
    }

    @Test
    fun `message kind recognizes only exact direct bot mention tokens`() {
        assertEquals(
            DiscordMessageKind.DIRECT_MESSAGE,
            discordMessageKind(false, false, "hello", "999"),
        )
        assertEquals(
            DiscordMessageKind.GUILD_MENTION,
            discordMessageKind(true, false, "hello <@999>", "999"),
        )
        assertEquals(
            DiscordMessageKind.GUILD_MENTION,
            discordMessageKind(true, false, "hello <@!999>", "999"),
        )
        assertEquals(
            DiscordMessageKind.GUILD_THREAD_MESSAGE,
            discordMessageKind(true, true, "hello", "999"),
        )
        assertEquals(
            DiscordMessageKind.IGNORED_GUILD_MESSAGE,
            discordMessageKind(true, false, "hello <@998>", "999"),
        )
        assertEquals(
            DiscordMessageKind.IGNORED_GUILD_MESSAGE,
            discordMessageKind(true, false, "hello <@&999>", "999"),
        )
        assertEquals(
            DiscordMessageKind.IGNORED_GUILD_MESSAGE,
            discordMessageKind(true, false, "hello @Sidekick", "999"),
        )
        assertEquals(
            DiscordMessageKind.IGNORED_GUILD_MESSAGE,
            discordMessageKind(true, false, "hello", "999"),
        )
    }

    @Test
    fun `ingress maps guild mention to isolated channel turn with real ids`() = runBlocking {
        val received = mutableListOf<Pair<ChatConversationId, IncomingMessage>>()
        val ingress =
            DiscordIngress(fileIngestor, runtimeScope) { conversationId, message, _ ->
                received += conversationId to message
            }

        ingress.receive(
            message(kind = DiscordMessageKind.GUILD_MENTION, text = "hello <@999>"),
            "999",
            ::sent,
        )

        val (conversation, incoming) = received.single()
        assertEquals("123456789012345678", conversation.channelId)
        assertEquals(ChatPlatform.DISCORD, conversation.platform)
        assertEquals(ChatConversationKind.CHANNEL, conversation.kind)
        assertEquals(null, conversation.threadId)
        assertEquals("234567890123456789", incoming.id)
        assertEquals(IncomingMessageType.EXPLICIT_MENTION, incoming.type)
    }

    @Test
    fun `ingress maps passive thread message to its existing session`() = runBlocking {
        val received = mutableListOf<Pair<ChatConversationId, IncomingMessage>>()
        val ingress =
            DiscordIngress(fileIngestor, runtimeScope) { conversationId, message, _ ->
                received += conversationId to message
            }

        ingress.receive(
            message(
                kind = DiscordMessageKind.GUILD_THREAD_MESSAGE,
                threadId = "234567890123456789",
            ),
            "999",
            ::sent,
        )

        val (conversation, incoming) = received.single()
        assertEquals("123456789012345678", conversation.channelId)
        assertEquals("234567890123456789", conversation.threadId)
        assertEquals(ChatConversationKind.CHANNEL, conversation.kind)
        assertEquals(IncomingMessageType.PASSIVE_MESSAGE, incoming.type)
    }

    @Test
    fun `guild thread event supplies parent project details and keeps the thread route`() =
        runBlocking {
            val parent = mock(GuildMessageChannelUnion::class.java)
            `when`(parent.id).thenReturn("123456789012345678")
            `when`(parent.name).thenReturn("support")
            val guild = mock(Guild::class.java)
            `when`(guild.id).thenReturn("456789012345678901")
            val channel =
                mock(
                    MessageChannelUnion::class.java,
                    withSettings().extraInterfaces(ThreadChannel::class.java),
                )
            val thread = channel as ThreadChannel
            `when`(thread.id).thenReturn("567890123456789012")
            `when`(thread.type).thenReturn(ChannelType.GUILD_PUBLIC_THREAD)
            `when`(thread.parentMessageChannel).thenReturn(parent)
            `when`(thread.guild).thenReturn(guild)
            val received = mutableListOf<Pair<ChatConversationId, ChatChannelDetails?>>()
            val ingress =
                DiscordIngress(fileIngestor, runtimeScope) { conversation, _, chat ->
                    received += conversation to chat.loadChannelDetails(conversation.channelId)
                    assertNull(chat.loadChannelDetails("567890123456789012"))
                }

            ingress.receive(jdaEvent(channel, "hello <@999>").toIncomingMessage(), "999", ::sent)

            assertEquals(
                ChatConversationId(
                    "123456789012345678",
                    "567890123456789012",
                    ChatPlatform.DISCORD,
                ) to
                    ChatChannelDetails(
                        ChannelVisibility.PRIVATE,
                        ChannelKind.CHANNEL,
                        workspaceId = "456789012345678901",
                        name = "support",
                    ),
                received.single(),
            )
        }

    @Test
    fun `ingress filters unsupported messages accepts attachments and deduplicates`() =
        runBlocking {
            val received = mutableListOf<String>()
            val sent = mutableListOf<String>()
            val ingress =
                DiscordIngress(fileIngestor, runtimeScope) { _, message, _ ->
                    received += message.id
                }
            val send: suspend (String) -> DiscordSentMessage = { text ->
                sent += text
                DiscordSentMessage("1", 1)
            }

            ingress.receive(message(id = "bot", isBot = true), "999", send)
            ingress.receive(message(id = "webhook", isWebhook = true), "999", send)
            ingress.receive(message(id = "blank", text = "  "), "999", send)
            ingress.receive(
                message(id = "file", files = listOf(file())),
                "999",
                send,
            )
            ingress.receive(message(id = "duplicate"), "999", send)
            ingress.receive(message(id = "duplicate"), "999", send)

            assertEquals(listOf("file", "duplicate"), received)
            assertEquals(emptyList(), sent)
        }

    @Test
    fun `unmentioned guild message with attachments is ignored before dedupe`() = runBlocking {
        val received = mutableListOf<String>()
        val sent = mutableListOf<String>()
        val ingress =
            DiscordIngress(fileIngestor, runtimeScope) { _, message, _ -> received += message.id }
        val send: suspend (String) -> DiscordSentMessage = { text ->
            sent += text
            DiscordSentMessage("1", 1)
        }
        val ignored =
            message(
                kind = DiscordMessageKind.IGNORED_GUILD_MESSAGE,
                files = listOf(file()),
            )

        ingress.receive(ignored, "999", send)
        ingress.receive(ignored.copy(kind = DiscordMessageKind.GUILD_MENTION), "999", send)

        assertEquals(listOf(ignored.id), received)
        assertEquals(emptyList(), sent)
    }

    @Test
    fun `guild mention attachments enter turn flow once`() = runBlocking {
        val received = mutableListOf<IncomingMessage>()
        val ingress =
            DiscordIngress(fileIngestor, runtimeScope) { _, message, _ ->
                received += message
            }
        val mentioned = message(kind = DiscordMessageKind.GUILD_MENTION, files = listOf(file()))

        ingress.receive(mentioned, "999", ::sent)
        ingress.receive(mentioned, "999", ::sent)

        assertEquals(listOf(file()), received.single().files)
    }

    @Test
    fun `attachment-only dm enters turn flow`() = runBlocking {
        val received = mutableListOf<IncomingMessage>()
        val ingress =
            DiscordIngress(fileIngestor, runtimeScope) { _, message, _ -> received += message }

        ingress.receive(message(text = "  ", files = listOf(file())), "999", ::sent)

        assertEquals("", received.single().text)
        assertEquals(listOf(file()), received.single().files)
    }

    @Test
    fun `reaction updates target each batch message rather than the adapter originating message`() =
        runBlocking {
            // Arrange
            val reactions = mutableListOf<Triple<String, String, Boolean>>()
            val handler =
                DiscordTurnOutput(
                    scope = runtimeScope,
                    updateReaction = { id, emoji, add -> reactions += Triple(id, emoji, add) },
                    send = ::sent,
                )
            val messages =
                (1..2).map {
                    IncomingMessage(
                        "m$it",
                        it.toLong(),
                        MessageAuthor("user", "User"),
                        "hello",
                        IncomingMessageType.EXPLICIT_MENTION,
                    )
                }

            // Act
            messages.forEach { handler.markProcessing(it) }
            messages.forEach { handler.markCompleted(it) }

            // Assert
            assertEquals(
                listOf(
                    Triple("m1", "👀", true),
                    Triple("m2", "👀", true),
                    Triple("m1", "👀", false),
                    Triple("m1", "✅", true),
                    Triple("m2", "👀", false),
                    Triple("m2", "✅", true),
                ),
                reactions,
            )
        }

    @Test
    fun `turn reactions move from processing to completed`() = runBlocking {
        val reactions = mutableListOf<Pair<String, Boolean>>()
        val handler =
            DiscordTurnOutput(
                scope = runtimeScope,
                updateReaction = { _, emoji, add -> reactions += emoji to add },
                send = ::sent,
            )
        val message =
            IncomingMessage(
                "message",
                1,
                MessageAuthor("user", "User"),
                "hello",
                IncomingMessageType.EXPLICIT_MENTION,
            )

        handler.markProcessing(message)
        handler.markCompleted(message)

        assertEquals(listOf("👀" to true, "👀" to false, "✅" to true), reactions)
    }

    @Test
    fun `failed turn removes processing reaction`() = runBlocking {
        val reactions = mutableListOf<Pair<String, Boolean>>()
        val handler =
            DiscordTurnOutput(
                scope = runtimeScope,
                updateReaction = { _, emoji, add -> reactions += emoji to add },
                send = ::sent,
            )
        val message =
            IncomingMessage(
                "message",
                1,
                MessageAuthor("user", "User"),
                "hello",
                IncomingMessageType.EXPLICIT_MENTION,
            )

        handler.markProcessing(message)
        handler.markFailed(message)

        assertEquals(listOf("👀" to true, "👀" to false), reactions)
    }

    @Test
    fun `processing lifecycle starts one typing heartbeat and closes it`() = runBlocking {
        var starts = 0
        var stops = 0
        val handler =
            DiscordTurnOutput(
                scope = runtimeScope,
                startTyping = {
                    starts += 1
                    AutoCloseable { stops += 1 }
                },
                send = ::sent,
            )
        val message =
            IncomingMessage(
                "message",
                1,
                MessageAuthor("user", "User"),
                "hello",
                IncomingMessageType.EXPLICIT_MENTION,
            )

        handler.begin()
        handler.markProcessing(message)
        handler.progress("working")
        handler.end()
        handler.end()

        assertEquals(1, starts)
        assertEquals(1, stops)
    }

    @Test
    fun `typing heartbeat refreshes until closed`() = runBlocking {
        val scope = SidekickCoroutineScope()
        val refreshed = CompletableDeferred<Unit>()
        var sends = 0
        val heartbeat =
            startDiscordTypingHeartbeat(
                scope = scope,
                sendTyping = {
                    sends += 1
                    if (sends == 2) refreshed.complete(Unit)
                },
                waitForRefresh = { if (sends >= 2) awaitCancellation() },
            )

        withTimeout(1_000) { refreshed.await() }
        heartbeat.close()
        scope.close()

        assertEquals(2, sends)
    }

    @Test
    fun `typing heartbeat refreshes before Discord indicator expires`() {
        assertEquals(8_000, discordTypingRefreshIntervalMs())
    }

    @Test
    fun `channel history returns a cursor only when more messages exist`() = runBlocking {
        val source = (101 downTo 1).map { historyMessage(it.toString()) }
        val calls = mutableListOf<Pair<String?, Int>>()

        val result =
            loadDiscordChannelHistory("channel", 100, null) { cursor, limit ->
                calls += cursor to limit
                val offset = cursor?.let { id -> source.indexOfFirst { it.id == id } + 1 } ?: 0
                source.drop(offset).take(limit)
            }

        assertEquals(listOf(null to 100, "2" to 1), calls)
        assertEquals((101 downTo 2).map(Int::toString), result.messages.map { it.id })
        assertEquals("2", result.nextCursor)
    }

    @Test
    fun `reply sends complete text in 2000 character chunks and returns last real metadata`() =
        runBlocking {
            val chunks = mutableListOf<String>()
            val handler =
                DiscordTurnOutput(runtimeScope) { text ->
                    chunks += text
                    DiscordSentMessage("reply-${chunks.size}", 1_000L + chunks.size)
                }

            val result = handler.deliver(AgentResponse("x".repeat(4_001)))

            assertEquals(listOf(2_000, 2_000, 1), chunks.map { it.length })
            assertEquals("x".repeat(4_001), chunks.joinToString(""))
            assertEquals("reply-3", result.messageId)
            assertEquals(1_003, result.timestamp)
        }

    @Test
    fun `reply does not split an emoji surrogate pair`() = runBlocking {
        val chunks = mutableListOf<String>()
        val handler =
            DiscordTurnOutput(runtimeScope) { text ->
                chunks += text
                DiscordSentMessage("reply", 1)
            }

        handler.deliver(AgentResponse("x".repeat(1_999) + "😀"))

        assertEquals(listOf(1_999, 2), chunks.map(String::length))
        assertEquals("x".repeat(1_999) + "😀", chunks.joinToString(""))
    }

    @Test
    fun `reply renders explicit status line as Discord subtext`() = runBlocking {
        val sent = mutableListOf<String>()
        val handler =
            DiscordTurnOutput(runtimeScope) { text ->
                sent += text
                DiscordSentMessage("reply", 1)
            }

        handler.deliver(
            AgentResponse("Try again."),
            ResponseMetadata.RuntimeFailure,
        )

        assertEquals("Try again.\n\n-# `[runtime failure]`", sent.single())
    }

    @Test
    fun `reply renders turn stats as Discord subtext`() = runBlocking {
        val sent = mutableListOf<String>()
        val handler =
            DiscordTurnOutput(runtimeScope) { text ->
                sent += text
                DiscordSentMessage("reply", 1)
            }

        handler.deliver(
            AgentResponse("Ready."),
            ResponseMetadata.Turn(TurnStats("normal", 65, 2, 1_200, 340)),
        )

        assertEquals("Ready.\n\n-# normal · 1m 5s · 1.2K → 340 · 2 tools", sent.single())
    }

    @Test
    fun `marker-only reply with stats is not sent`() = runBlocking {
        var sends = 0
        val handler =
            DiscordTurnOutput(runtimeScope) {
                sends += 1
                DiscordSentMessage("reply", 1)
            }

        val result =
            handler.deliver(
                AgentResponse(SystemPromptBuilder.NO_REPLY_MARKER),
                ResponseMetadata.Turn(TurnStats("normal", 65, 2, 1_200, 340)),
            )

        assertEquals(0, sends)
        assertEquals("no_reply:${result.timestamp}", result.messageId)
    }

    @Test
    fun `normalized discord ingress runs existing turn flow and sends observable reply`() =
        runBlocking {
            val config =
                AgentConfig(
                    "Sidekick",
                    dir.resolve("state").toString(),
                    dir.resolve("workspace").toString(),
                )
            config.botUsername = "999"
            val projects = sqliteProjectsRepository(config)
            val store = FilesystemConversationStateStore(config, ChatPlatform.DISCORD)
            val manager =
                SessionManager(
                    store,
                    virtualPathsFactory(config, ChatPlatform.DISCORD),
                    SessionContextCompactor { _, _, messages ->
                        "summary for ${messages.size} messages"
                    },
                    ProjectContexts(),
                )
            val coordinator =
                TurnCoordinator(
                    sessions = manager,
                    participation =
                        TurnParticipation(
                            config,
                            DeterministicParticipationClassifier(),
                            mock(LlmParticipationClassifier::class.java) {
                                error("classifier should not run for a DM")
                            },
                        ),
                    agent =
                        AgentTurnExecutor { turn, _, _ ->
                            assertEquals("hello", turn.messages.single().text)
                            TurnExecutionResult.Completed(
                                AgentResponse("hello from Sidekick"),
                                AgentStats("normal", AgentUsageStats()),
                            )
                        },
                    skills = StubSkillsCatalog(),
                )
            val scopeJob = SupervisorJob()
            val scope = SidekickCoroutineScope(CoroutineScope(scopeJob))
            val usecase =
                ReceiveChatMessageUsecase(
                    IncomingMessageQueue(scope, coordinator, InMemoryIncomingMessagesRepository()),
                    InMemoryChatSessions().chatSubscriptions,
                    Projects(projects, ChatPlatform.DISCORD),
                    usersService(),
                )
            val sent = mutableListOf<String>()
            val ingress =
                DiscordIngress(fileIngestor, runtimeScope) { conversationId, message, chat ->
                    usecase.execute(
                        ReceiveChatMessageUsecase.Command(conversationId, message, chat)
                    )
                }

            val channel = mock(MessageChannelUnion::class.java)
            `when`(channel.id).thenReturn("123456789012345678")
            `when`(channel.name).thenReturn("discord-user")
            `when`(channel.type).thenReturn(ChannelType.PRIVATE)

            ingress.receive(jdaEvent(channel, "hello").toIncomingMessage(), "999") { text ->
                sent += text
                DiscordSentMessage("456789012345678901", 1_789_000_001)
            }
            withTimeout(5_000) { scopeJob.children.toList().forEach { it.join() } }

            val id = ConversationId("123456789012345678", "")
            val state = store.load(id)
            assertTrue(sent.single().startsWith("hello from Sidekick\n\n-# normal · "))
            assertEquals(
                listOf(SessionMessageRole.USER, SessionMessageRole.ASSISTANT),
                state.messages.map { it.role },
            )
            assertEquals("456789012345678901", state.messages.last().id)
            val project = assertNotNull(sqliteProjectsRepository(config).findByUid(id.channelId))
            assertEquals(ProjectType.DM, project.type)
            assertEquals("discord-user", project.name)
            assertEquals(ChannelKind.DM, project.channelKind)
            assertNull(project.isShared)
            assertNull(project.chatWorkspaceId)
            assertFalse(Files.exists(dir.resolve("state/slack/channels/123456789012345678")))
            scope.close()
        }

    @Test
    fun `normalized guild mention runs existing turn flow in isolated root conversation`() =
        runBlocking {
            val config =
                AgentConfig(
                    "Sidekick",
                    dir.resolve("state").toString(),
                    dir.resolve("workspace").toString(),
                )
            config.botUsername = "999"
            val projects = sqliteProjectsRepository(config)
            val store = FilesystemConversationStateStore(config, ChatPlatform.DISCORD)
            val manager =
                SessionManager(
                    store,
                    virtualPathsFactory(config, ChatPlatform.DISCORD),
                    SessionContextCompactor { _, _, messages ->
                        "summary for ${messages.size} messages"
                    },
                    ProjectContexts(),
                )
            val coordinator =
                TurnCoordinator(
                    sessions = manager,
                    participation =
                        TurnParticipation(
                            config,
                            DeterministicParticipationClassifier(),
                            mock(LlmParticipationClassifier::class.java) {
                                error("classifier should not run for a mention")
                            },
                        ),
                    agent =
                        AgentTurnExecutor { turn, _, _ ->
                            assertEquals("hello <@999>", turn.messages.single().text)
                            TurnExecutionResult.Completed(
                                AgentResponse("guild reply"),
                                AgentStats("normal", AgentUsageStats()),
                            )
                        },
                    skills = StubSkillsCatalog(),
                )
            val scopeJob = SupervisorJob()
            val scope = SidekickCoroutineScope(CoroutineScope(scopeJob))
            val usecase =
                ReceiveChatMessageUsecase(
                    IncomingMessageQueue(scope, coordinator, InMemoryIncomingMessagesRepository()),
                    InMemoryChatSessions().chatSubscriptions,
                    Projects(projects, ChatPlatform.DISCORD),
                    usersService(),
                )
            val sent = mutableListOf<String>()
            val ingress =
                DiscordIngress(fileIngestor, runtimeScope) { conversationId, message, chat ->
                    usecase.execute(
                        ReceiveChatMessageUsecase.Command(conversationId, message, chat)
                    )
                }

            ingress.receive(
                message(kind = DiscordMessageKind.GUILD_MENTION, text = "hello <@999>")
                    .copy(
                        guildId = "456789012345678901",
                        channelName = "support",
                    ),
                "999",
            ) { text ->
                sent += text
                DiscordSentMessage("456789012345678901", 1_789_000_001)
            }
            withTimeout(5_000) { scopeJob.children.toList().forEach { it.join() } }

            val id = ConversationId("123456789012345678", "234567890123456789")
            val state = store.load(id)
            assertTrue(sent.single().startsWith("guild reply\n\n-# normal · "))
            assertEquals(
                listOf(SessionMessageRole.USER, SessionMessageRole.ASSISTANT),
                state.messages.map { it.role },
            )
            assertEquals("456789012345678901", state.messages.last().id)
            val project = assertNotNull(sqliteProjectsRepository(config).findByUid(id.channelId))
            assertEquals(ProjectType.PRIVATE, project.type)
            assertEquals("support", project.name)
            assertEquals(ChannelKind.CHANNEL, project.channelKind)
            assertEquals("456789012345678901", project.chatWorkspaceId)
            assertNull(project.isShared)
            scope.close()
        }

    @Test
    fun `Discord guild thread passive command text steers and stays subscribed while non-leading nickname mention unsubscribes and resumes`() =
        runBlocking {
            val config =
                AgentConfig(
                    "Sidekick",
                    dir.resolve("state").toString(),
                    dir.resolve("workspace").toString(),
                )
            config.botUsername = "999"
            val chatSessions = InMemoryChatSessions()
            val store = FilesystemConversationStateStore(config, ChatPlatform.DISCORD)
            val turn1Started = CompletableDeferred<Unit>()
            val allowDrain = CompletableDeferred<Unit>()
            val seenTurns = mutableListOf<List<String>>()
            val turns =
                listOf<suspend (RecordedTurn, AgentSteering) -> RecordedTurn>(
                        { _, steer ->
                            turn1Started.complete(Unit)
                            allowDrain.await()
                            checkNotNull(steer.drain())
                        },
                        { turn, _ -> turn },
                        { turn, _ -> turn },
                    )
                    .iterator()
            val coordinator =
                TurnCoordinator(
                    sessions =
                        SessionManager(
                            store,
                            virtualPathsFactory(config, ChatPlatform.DISCORD),
                            SessionContextCompactor { _, _, _ -> error("No compaction expected") },
                            ProjectContexts(),
                        ),
                    participation =
                        TurnParticipation(
                            config,
                            DeterministicParticipationClassifier(),
                            ParticipationClassifier {
                                TurnParticipationDecision.Respond(
                                    TurnParticipationReason.CLASSIFIER
                                )
                            },
                        ),
                    agent =
                        AgentTurnExecutor { turn, _, steer ->
                            seenTurns += turns.next()(turn, steer).messages.map { it.id }
                            TurnExecutionResult.Completed(
                                AgentResponse("guild answer"),
                                AgentStats("normal", AgentUsageStats()),
                            )
                        },
                    skills = StubSkillsCatalog(),
                )
            val scopeJob = SupervisorJob()
            val scope = SidekickCoroutineScope(CoroutineScope(scopeJob))
            val usecase =
                ReceiveChatMessageUsecase(
                    IncomingMessageQueue(scope, coordinator, InMemoryIncomingMessagesRepository()),
                    chatSessions.chatSubscriptions,
                    Projects(InMemoryProjectsRepository(), ChatPlatform.DISCORD),
                    usersService(),
                )
            val sent = mutableListOf<String>()
            val ingress =
                DiscordIngress(fileIngestor, runtimeScope) { conversationId, message, chat ->
                    usecase.execute(
                        ReceiveChatMessageUsecase.Command(conversationId, message, chat)
                    )
                }
            val parent = mock(GuildMessageChannelUnion::class.java)
            `when`(parent.id).thenReturn("123456789012345678")
            `when`(parent.name).thenReturn("support")
            val channel =
                mock(
                    MessageChannelUnion::class.java,
                    withSettings().extraInterfaces(ThreadChannel::class.java),
                )
            val thread = channel as ThreadChannel
            `when`(thread.id).thenReturn("thread-1")
            `when`(thread.type).thenReturn(ChannelType.GUILD_PUBLIC_THREAD)
            `when`(thread.parentMessageChannel).thenReturn(parent)
            val guild = mock(Guild::class.java)
            `when`(guild.id).thenReturn("456789012345678901")
            `when`(thread.guild).thenReturn(guild)
            val source = SubscriptionSource("discord:Thread", "thread-1")

            suspend fun sendGuild(id: String, text: String) {
                val event = jdaEvent(channel, text, id)
                ingress.receive(event.toIncomingMessage(), "999") { reply ->
                    sent += reply
                    DiscordSentMessage("reply-$id", 1_789_000_001)
                }
            }

            withTimeout(10_000) {
                sendGuild("m1", "<@999> start")
                turn1Started.await()
                sendGuild("m2", "don't reply")
                val routeDuringSteering = chatSessions.subscriptions.findSessionUids(source)
                allowDrain.complete(Unit)
                scopeJob.children.toList().forEach { it.join() }

                sendGuild("m3", "unsubscribe")
                scopeJob.children.toList().forEach { it.join() }
                val routeAfterPassive = chatSessions.subscriptions.findSessionUids(source)

                sendGuild("m4", "hey <@!999> unsubscribe")
                val routeAfterExplicitUnsub = chatSessions.subscriptions.findSessionUids(source)

                sendGuild("m5", "ignored passive")
                sendGuild("m6", "<@999> resume")
                scopeJob.children.toList().forEach { it.join() }

                assertEquals(setOf("123456789012345678:thread-1"), routeDuringSteering)
                assertEquals(setOf("123456789012345678:thread-1"), routeAfterPassive)
                assertEquals(emptySet(), routeAfterExplicitUnsub)
                assertEquals(
                    setOf("123456789012345678:thread-1"),
                    chatSessions.subscriptions.findSessionUids(source),
                )
                assertEquals(
                    listOf(listOf("m1", "m2"), listOf("m3"), listOf("m6")),
                    seenTurns,
                )
                assertEquals(
                    listOf("m1", "m2", "m3", "m6"),
                    store
                        .load(ConversationId("123456789012345678", "thread-1"))
                        .messages
                        .filter { it.role == SessionMessageRole.USER }
                        .map { it.id },
                )
                assertEquals("Unsubscribed. Mention me to resume", sent[2])
            }
            scope.close()
        }

    @Test
    fun `Discord DM command text including bot mention syntax stays subscribed and runs normal turn`() =
        runBlocking {
            val config =
                AgentConfig(
                    "Sidekick",
                    dir.resolve("state").toString(),
                    dir.resolve("workspace").toString(),
                )
            config.botUsername = "999"
            val chatSessions = InMemoryChatSessions()
            val coordinator =
                TurnCoordinator(
                    sessions =
                        SessionManager(
                            FilesystemConversationStateStore(config, ChatPlatform.DISCORD),
                            virtualPathsFactory(config, ChatPlatform.DISCORD),
                            SessionContextCompactor { _, _, _ -> error("No compaction expected") },
                            ProjectContexts(),
                        ),
                    participation =
                        TurnParticipation(
                            config,
                            DeterministicParticipationClassifier(),
                            mock(LlmParticipationClassifier::class.java) {
                                error("classifier should not run for a DM")
                            },
                        ),
                    agent =
                        AgentTurnExecutor { _, _, _ ->
                            TurnExecutionResult.Completed(
                                AgentResponse("dm answer"),
                                AgentStats("normal", AgentUsageStats()),
                            )
                        },
                    skills = StubSkillsCatalog(),
                )
            val scopeJob = SupervisorJob()
            val scope = SidekickCoroutineScope(CoroutineScope(scopeJob))
            val usecase =
                ReceiveChatMessageUsecase(
                    IncomingMessageQueue(scope, coordinator, InMemoryIncomingMessagesRepository()),
                    chatSessions.chatSubscriptions,
                    Projects(InMemoryProjectsRepository(), ChatPlatform.DISCORD),
                    usersService(),
                )
            val sent = mutableListOf<String>()
            val ingress =
                DiscordIngress(fileIngestor, runtimeScope) { conversationId, message, chat ->
                    usecase.execute(
                        ReceiveChatMessageUsecase.Command(conversationId, message, chat)
                    )
                }
            val channel = mock(MessageChannelUnion::class.java)
            `when`(channel.id).thenReturn("123456789012345678")
            `when`(channel.name).thenReturn("discord-user")
            `when`(channel.type).thenReturn(ChannelType.PRIVATE)

            ingress.receive(jdaEvent(channel, "<@!999> unsubscribe").toIncomingMessage(), "999") {
                reply ->
                sent += reply
                DiscordSentMessage("456789012345678901", 1_789_000_001)
            }
            withTimeout(5_000) { scopeJob.children.toList().forEach { it.join() } }

            assertEquals(
                setOf("123456789012345678:"),
                chatSessions.subscriptions.findSessionUids(
                    SubscriptionSource("discord:DM", "123456789012345678")
                ),
            )
            assertTrue(sent.single().startsWith("dm answer\n\n-# normal · "))
            scope.close()
        }

    private fun jdaEvent(
        channel: MessageChannelUnion,
        text: String,
        messageId: String = "234567890123456789",
    ): MessageReceivedEvent {
        val author = mock(User::class.java)
        `when`(author.id).thenReturn("345678901234567890")
        `when`(author.name).thenReturn("User")
        val bot = mock(SelfUser::class.java)
        `when`(bot.id).thenReturn("999")
        val jda = mock(JDA::class.java)
        `when`(jda.selfUser).thenReturn(bot)
        val message = mock(Message::class.java)
        `when`(message.id).thenReturn(messageId)
        `when`(message.timeCreated)
            .thenReturn(Instant.ofEpochMilli(1_789_000_000).atOffset(ZoneOffset.UTC))
        `when`(message.author).thenReturn(author)
        `when`(message.channel).thenReturn(channel)
        `when`(message.contentRaw).thenReturn(text)
        return MessageReceivedEvent(jda, 1, message)
    }

    private fun message(
        id: String = "234567890123456789",
        text: String = " hello ",
        files: List<IncomingChatFile> = emptyList(),
        kind: DiscordMessageKind = DiscordMessageKind.DIRECT_MESSAGE,
        threadId: String? = null,
        isBot: Boolean = false,
        isWebhook: Boolean = false,
    ) =
        DiscordIncomingMessage(
            id = id,
            channelId = "123456789012345678",
            createdAtMs = 1_789_000_000,
            authorId = "345678901234567890",
            authorName = "User",
            text = text,
            files = files,
            kind = kind,
            threadId = threadId,
            isBot = isBot,
            isWebhook = isWebhook,
        )

    private fun sent(text: String): DiscordSentMessage =
        DiscordSentMessage("sent", text.length.toLong())

    private fun file() =
        IncomingChatFile(
            "file",
            "report.csv",
            "text/csv",
            "csv",
            "https://cdn.discordapp.com/file",
            "https://cdn.discordapp.com/file",
            null,
        )

    private fun historyMessage(id: String) =
        DiscordChannelHistoryMessage(
            id,
            "2026-09-09T10:00:00Z",
            "user",
            "User",
            false,
            "message $id",
            null,
        )
}
