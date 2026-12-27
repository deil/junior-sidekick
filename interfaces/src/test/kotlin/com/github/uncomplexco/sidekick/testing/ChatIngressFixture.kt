package com.github.uncomplexco.sidekick.testing

import com.github.uncomplexco.sidekick.application.agent.AgentResponse
import com.github.uncomplexco.sidekick.application.chat.ChatConversationId
import com.github.uncomplexco.sidekick.application.chat.ChatMessageEvent
import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapterFactory
import com.github.uncomplexco.sidekick.application.chat.ChatSubscriptions
import com.github.uncomplexco.sidekick.application.chat.Inbox
import com.github.uncomplexco.sidekick.application.chat.PublishedMessage
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.core.Project
import com.github.uncomplexco.sidekick.application.core.Projects
import com.github.uncomplexco.sidekick.application.core.UsersService
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.application.turn.ResponseDelivery
import com.github.uncomplexco.sidekick.application.turn.ResponseMetadata
import com.github.uncomplexco.sidekick.application.turn.TurnCoordinator
import com.github.uncomplexco.sidekick.application.turn.TurnFactory
import com.github.uncomplexco.sidekick.ports.InboxRepository
import com.github.uncomplexco.sidekick.ports.ProjectsRepository
import com.github.uncomplexco.sidekick.ports.SessionsRepository
import com.github.uncomplexco.sidekick.ports.UsersRepository
import com.github.uncomplexco.sidekick.usecases.ReceiveChatMessageUsecase
import java.time.Clock
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withTimeout

internal class ChatIngressFixture(
    scope: SidekickCoroutineScope,
    turns: TurnCoordinator,
    chat: ChatPlatformAdapter,
    subscriptions: ChatSubscriptions,
    projects: ProjectsRepository,
    users: UsersService,
    sessions: SessionsRepository,
    items: InboxRepository,
    turnFactory: TurnFactory,
) {
    constructor(
        scope: SidekickCoroutineScope,
        turns: TurnCoordinator,
        chat: ChatPlatformAdapter,
        chatSessions: InMemoryChatSessions,
        projects: ProjectsRepository,
        users: UsersService,
        turnFactory: TurnFactory,
    ) : this(
        scope,
        turns,
        chat,
        chatSessions.chatSubscriptions,
        projects,
        users,
        chatSessions.sessions,
        InMemoryInboxRepository(chatSessions.sessions),
        turnFactory,
    )

    val inbox =
        Inbox(
            scope,
            items,
            sessions,
            projects,
            ChatPlatformAdapterFactory(listOf(chat)),
        ) { conversationId, batch, adapter, inbox ->
            turns.runIncoming(conversationId, batch, adapter.platform, inbox)
        }
    val receive =
        ReceiveChatMessageUsecase(
            inbox,
            subscriptions,
            Projects(projects, chat.platform),
            users,
            turnFactory,
        )
}

internal class ChatAdmissionFixture(
    val chat: StubChatAdapter = StubChatAdapter(),
    val users: UsersRepository = InMemoryUsersRepository(),
    clock: Clock = Clock.systemUTC(),
    deliverReply: (suspend (AgentResponse) -> PublishedMessage)? = null,
) {
    val chatSessions = InMemoryChatSessions()
    val projectsRepo = InMemoryProjectsRepository()
    val dispatched = mutableListOf<Pair<ConversationId, ChatMessageEvent>>()
    private val turnFactory =
        deliverReply?.let { sendReply ->
            val delivery =
                object : ResponseDelivery {
                    override suspend fun deliver(
                        response: AgentResponse,
                        metadata: ResponseMetadata,
                    ): PublishedMessage = sendReply(response)
                }
            StubTurnFactory(chat.output.copy(delivery = delivery), chat.openedEvents)
        } ?: chat.turnFactory
    private val job = SupervisorJob()
    private val inbox =
        Inbox(
            SidekickCoroutineScope(CoroutineScope(job)),
            InMemoryInboxRepository(chatSessions.sessions),
            chatSessions.sessions,
            projectsRepo,
            ChatPlatformAdapterFactory(listOf(chat)),
        ) { session, items, _, _ ->
            dispatched += items.map { session to it.chatEvent() }
        }
    val usecase =
        ReceiveChatMessageUsecase(
            inbox,
            chatSessions.chatSubscriptions,
            Projects(projectsRepo, chat.platform),
            UsersService(users, clock),
            turnFactory,
        )

    fun recordProject(channel: String): Long {
        val project = Project(channel, chat.platform, channel, channel, Instant.EPOCH)
        check(projectsRepo.addIfAbsent(project))
        return requireNotNull(projectsRepo.findByUid(channel)?.id)
    }

    suspend fun subscribe(chatId: ChatConversationId) {
        chatSessions.chatSubscriptions.subscribe(chatId, recordProject(chatId.channelId))
    }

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
