package com.github.uncomplexco.sidekick.adapters.slack

import com.github.uncomplexco.sidekick.adapters.chat.ChatUiRenderer
import com.github.uncomplexco.sidekick.adapters.chat.DefaultTurnFactory
import com.github.uncomplexco.sidekick.adapters.files.FilesystemConversationStateStore
import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.agent.AgentTurnExecutor
import com.github.uncomplexco.sidekick.application.chat.ChatConversationId
import com.github.uncomplexco.sidekick.application.chat.ChatMessageEvent
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapterFactory
import com.github.uncomplexco.sidekick.application.chat.Inbox
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.application.context.ProjectContexts
import com.github.uncomplexco.sidekick.application.context.SessionContextCompactor
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.conversation.SessionManager
import com.github.uncomplexco.sidekick.application.core.Project
import com.github.uncomplexco.sidekick.application.core.Projects
import com.github.uncomplexco.sidekick.application.core.Session
import com.github.uncomplexco.sidekick.application.core.SubscriptionSource
import com.github.uncomplexco.sidekick.application.core.User
import com.github.uncomplexco.sidekick.application.core.UsersService
import com.github.uncomplexco.sidekick.application.runtime.SharedContext
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.application.turn.DeterministicParticipationClassifier
import com.github.uncomplexco.sidekick.application.turn.TurnCoordinator
import com.github.uncomplexco.sidekick.application.turn.TurnFactory
import com.github.uncomplexco.sidekick.application.turn.TurnParticipation
import com.github.uncomplexco.sidekick.application.utils.ImageSummarizer
import com.github.uncomplexco.sidekick.ports.InboxItem
import com.github.uncomplexco.sidekick.ports.InboxRepository
import com.github.uncomplexco.sidekick.ports.SessionsRepository
import com.github.uncomplexco.sidekick.testing.InMemoryChatSessions
import com.github.uncomplexco.sidekick.testing.InMemoryInboxRepository
import com.github.uncomplexco.sidekick.testing.InMemoryProjectsRepository
import com.github.uncomplexco.sidekick.testing.InMemoryUsersRepository
import com.github.uncomplexco.sidekick.testing.StubSkillsCatalog
import com.github.uncomplexco.sidekick.testing.chatEvent
import com.github.uncomplexco.sidekick.testing.virtualPathsFactory
import com.github.uncomplexco.sidekick.usecases.ReceiveChatMessageUsecase
import com.slack.api.Slack
import com.slack.api.app_backend.SlackSignature
import com.slack.api.bolt.AppConfig
import com.slack.api.bolt.request.RequestHeaders
import com.slack.api.bolt.request.builtin.EventRequest
import com.slack.api.bolt.response.Response
import com.slack.api.methods.response.conversations.ConversationsInfoResponse
import com.slack.api.methods.response.users.UsersInfoResponse
import com.slack.api.model.Conversation
import com.slack.api.model.User as SlackUser
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement

internal data class EnqueuedEntry(
    val sessionUid: String,
    val type: String,
    val event: ChatMessageEvent,
)

internal data class DispatchedBatch(
    val conversationId: ConversationId,
    val chatConversationId: ChatConversationId,
    val messages: List<IncomingMessage>,
)

internal class SlackSubsystemHarness(
    dir: Path,
    agent: AgentTurnExecutor? = null,
    onBatch:
        suspend SlackSubsystemHarness.(
            ConversationId,
            List<InboxItem>,
            ChatPlatformAdapter,
            Inbox,
        ) -> Unit =
        { _, _, _, _ ->
        },
) : AutoCloseable {
    val slack =
        SlackActivityApi { 0L }
            .apply {
                userDetails = ::defaultSlackUser
                channelDetails = { channelId ->
                    ConversationsInfoResponse().apply {
                        isOk = true
                        channel =
                            Conversation().apply {
                                id = channelId
                                isIm = channelId.startsWith("D")
                                name = if (isIm) null else "channel-$channelId"
                            }
                    }
                }
            }
    val chatSessions = InMemoryChatSessions()
    val projectsRepo = InMemoryProjectsRepository()
    val usersRepo = InMemoryUsersRepository()

    private val recordedEnqueued = RecordingInboxRepository(chatSessions.sessions)
    private val recordedDispatched = mutableListOf<DispatchedBatch>()
    private val scopeJob = SupervisorJob()
    private val scope = SidekickCoroutineScope(CoroutineScope(scopeJob))
    private val eventExecutor = SlackEventExecutor()
    private val config = AgentConfig("Sidekick", dir.resolve("state").toString(), dir.toString())
    private val fileIngestor =
        SlackFileIngestor(
            "xoxb-test",
            virtualPathsFactory(config, ChatPlatform.SLACK),
            object : ImageSummarizer {
                override suspend fun summarize(imagePath: Path): ImageSummarizer.Result =
                    error("No image summarization expected")
            },
        )
    private val appConfig =
        AppConfig.builder()
            .slack(
                object : Slack() {
                    override fun methods() = slack.client

                    override fun methods(token: String?) = slack.client

                    override fun methods(token: String?, teamId: String?) = slack.client
                }
            )
            .singleTeamBotToken("xoxb-test")
            .signingSecret(SIGNING_SECRET)
            .build()
    private val app: com.slack.api.bolt.App
    private val signatureGenerator = SlackSignature.Generator(SIGNING_SECRET)
    val turnFactory: TurnFactory

    init {
        usernamesCache.clear()
        val factory = SlackAppFactory()
        val client = factory.slackClient(appConfig)
        val slackPlatform =
            factory.slackPlatform(
                client,
                fileIngestor,
                SlackApiClientImpl(),
                SlackBotProfile(),
            )
        val chatAdapters = ChatPlatformAdapterFactory(listOf(slackPlatform))
        turnFactory =
            DefaultTurnFactory(chatAdapters, scope, ChatUiRenderer(), slackClient = client)
        val turns = agent?.let(::coordinator)
        val inbox =
            Inbox(
                scope,
                recordedEnqueued,
                chatSessions.sessions,
                projectsRepo,
                chatAdapters = chatAdapters,
            ) { conversationId, items, chat, inbox ->
                val events = items.map(InboxItem::chatEvent)
                val first = events.first()
                synchronized(recordedDispatched) {
                    recordedDispatched +=
                        DispatchedBatch(
                            conversationId,
                            ChatConversationId(first.channelId, first.threadId),
                            events.map { it.message },
                        )
                }
                turns?.runIncoming(conversationId, items, chat.platform, inbox)
                onBatch(this, conversationId, items, chat, inbox)
            }
        val receiveChatMessage =
            ReceiveChatMessageUsecase(
                inbox,
                chatSessions.chatSubscriptions,
                Projects(projectsRepo, ChatPlatform.SLACK),
                UsersService(usersRepo),
                turnFactory,
            )
        app =
            factory.slackApp(
                agentConfig = config,
                slackAdapterConfig = appConfig,
                sharedContext = SharedContext(),
                eventDeduper = HandledEventsDeduper(),
                receiveChatMessage = receiveChatMessage,
                inbox = inbox,
                slack = slackPlatform,
                eventExecutor = eventExecutor,
            )
    }

    private fun coordinator(agent: AgentTurnExecutor) =
        TurnCoordinator(
            SessionManager(
                FilesystemConversationStateStore(config, ChatPlatform.SLACK),
                virtualPathsFactory(config, ChatPlatform.SLACK),
                SessionContextCompactor { _, _, _ -> error("No compaction expected") },
                ProjectContexts(),
            ),
            TurnParticipation(config, DeterministicParticipationClassifier()) {
                error("No model classification expected")
            },
            agent,
            StubSkillsCatalog(),
            turnFactory,
        )

    val enqueued: List<EnqueuedEntry>
        get() = recordedEnqueued.entries()

    val enqueuedMessageIds: List<String>
        get() = enqueued.map { it.event.message.id }

    val dispatched: List<DispatchedBatch>
        get() = synchronized(recordedDispatched) { recordedDispatched.toList() }

    val replies: List<String>
        get() = slack.replies.map { it.text }

    fun project(channelId: String): Project? = projectsRepo.findByUid(channelId)

    fun session(uid: String): Session? = chatSessions.sessions.findByUid(uid)

    fun subscribedUids(channelId: String, threadId: String): Set<String> =
        chatSessions.subscriptions.findSessionUids(
            SubscriptionSource("slack:Thread", "$channelId:$threadId")
        )

    fun user(chatId: String): User? = usersRepo.findByChatId(chatId)

    fun publishAppMention(
        channel: String,
        ts: String,
        text: String,
        user: String = "U_ALICE",
        threadTs: String? = null,
    ): Response {
        val threadField = threadTs?.let { ""","thread_ts":"$it"""" }.orEmpty()
        return publishRawEvent(
            """{"type":"app_mention","channel":"$channel","ts":"$ts",""" +
                """"user":"$user","text":"$text"$threadField}"""
        )
    }

    fun publishMessage(
        channel: String,
        ts: String,
        text: String,
        user: String = "U_ALICE",
        threadTs: String? = null,
        channelType: String = "channel",
    ): Response {
        val threadField = threadTs?.let { ""","thread_ts":"$it"""" }.orEmpty()
        return publishRawEvent(
            """{"type":"message","channel":"$channel","channel_type":"$channelType",""" +
                """"ts":"$ts","user":"$user","text":"$text"$threadField}"""
        )
    }

    fun publishFileShare(
        channel: String,
        ts: String,
        text: String,
        fileId: String,
        downloadUrl: String = "https://files.slack.com/$fileId",
        user: String = "U_ALICE",
        threadTs: String? = null,
        channelType: String = "channel",
    ): Response {
        val threadField = threadTs?.let { ""","thread_ts":"$it"""" }.orEmpty()
        val fileJson =
            """{"id":"$fileId","name":"$fileId.txt","mimetype":"text/plain",""" +
                """"filetype":"text","permalink":"https://slack.example/$fileId",""" +
                """"url_private_download":"$downloadUrl"}"""
        return publishRawEvent(
            """{"type":"message","subtype":"file_share","channel":"$channel",""" +
                """"channel_type":"$channelType","ts":"$ts","user":"$user",""" +
                """"text":"$text"$threadField,"files":[$fileJson]}"""
        )
    }

    fun publishAssistantMessage(
        channel: String,
        threadTs: String,
        ts: String,
        text: String,
        user: String = "U_ALICE",
    ): Response =
        publishMessage(
            channel = channel,
            ts = ts,
            text = text,
            user = user,
            threadTs = threadTs,
            channelType = "im",
        )

    fun publishAssistantFileShare(
        channel: String,
        threadTs: String,
        ts: String,
        text: String,
        fileId: String,
        downloadUrl: String = "https://files.slack.com/$fileId",
        user: String = "U_ALICE",
    ): Response =
        publishFileShare(
            channel = channel,
            ts = ts,
            text = text,
            fileId = fileId,
            downloadUrl = downloadUrl,
            user = user,
            threadTs = threadTs,
            channelType = "im",
        )

    fun publishStop(
        channel: String,
        threadTs: String,
        eventTs: String,
        user: String = "U_ALICE",
    ): Response =
        publishRawEvent(
            """{"type":"agent_session_stopped","channel":"$channel",""" +
                """"thread_ts":"$threadTs","event_ts":"$eventTs","user":"$user"}"""
        )

    fun publishAppHomeOpened(user: String): Response =
        publishRawEvent("""{"type":"app_home_opened","user":"$user","tab":"home"}""")

    fun publishRawEvent(eventJson: String): Response {
        val body = """{"type":"event_callback","team_id":"T123","event":$eventJson}"""
        val timestamp = Instant.now().epochSecond.toString()
        val signature = signatureGenerator.generate(timestamp, body)
        val headers =
            RequestHeaders(
                mapOf(
                    SlackSignature.HeaderNames.X_SLACK_REQUEST_TIMESTAMP to listOf(timestamp),
                    SlackSignature.HeaderNames.X_SLACK_SIGNATURE to listOf(signature),
                )
            )
        return app.run(EventRequest(body, headers))
    }

    fun awaitFifo() {
        eventExecutor.executorService.submit {}.get(5, TimeUnit.SECONDS)
    }

    fun awaitQueueIdle() {
        awaitFifo()
        runBlocking { withTimeout(5_000) { scopeJob.children.toList().forEach { it.join() } } }
    }

    override fun close() {
        eventExecutor.close()
        scope.close()
        runBlocking { withTimeout(5_000) { scopeJob.join() } }
        app.executorService().shutdownNow()
        usernamesCache.clear()
    }

    private class RecordingInboxRepository(sessions: SessionsRepository) : InboxRepository {
        private val delegate = InMemoryInboxRepository(sessions)
        private val recorded = mutableListOf<EnqueuedEntry>()

        @Synchronized fun entries(): List<EnqueuedEntry> = recorded.toList()

        override suspend fun enqueue(sessionUid: String, type: String, payload: JsonElement) {
            delegate.enqueue(sessionUid, type, payload)
            val event = Json.decodeFromJsonElement<ChatMessageEvent>(payload)
            synchronized(this) { recorded += EnqueuedEntry(sessionUid, type, event) }
        }

        override suspend fun drain(sessionUid: String) = delegate.drain(sessionUid)
    }

    companion object {
        private const val SIGNING_SECRET = "test-signing-secret"

        fun defaultSlackUser(userId: String) =
            UsersInfoResponse().apply {
                isOk = true
                user =
                    SlackUser().apply {
                        id = userId
                        realName = "User $userId"
                        teamId = "T123"
                        isBot = false
                        isRestricted = false
                        isUltraRestricted = false
                        profile =
                            SlackUser.Profile().apply {
                                email = "${userId.lowercase()}@example.com"
                            }
                    }
            }
    }
}
