package com.github.uncomplexco.sidekick.testing

import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.chat.ChatSubscriptions
import com.github.uncomplexco.sidekick.application.chat.Inbox
import com.github.uncomplexco.sidekick.application.core.Projects
import com.github.uncomplexco.sidekick.application.core.UsersService
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.application.turn.TurnCoordinator
import com.github.uncomplexco.sidekick.application.turn.TurnTrigger
import com.github.uncomplexco.sidekick.ports.InboxRepository
import com.github.uncomplexco.sidekick.ports.ProjectsRepository
import com.github.uncomplexco.sidekick.ports.SessionsRepository
import com.github.uncomplexco.sidekick.usecases.ReceiveChatMessageUsecase

internal class ChatIngressFixture(
    scope: SidekickCoroutineScope,
    turns: TurnCoordinator,
    chat: ChatPlatformAdapter,
    subscriptions: ChatSubscriptions,
    projects: ProjectsRepository,
    users: UsersService,
    sessions: SessionsRepository,
    items: InboxRepository,
) {
    constructor(
        scope: SidekickCoroutineScope,
        turns: TurnCoordinator,
        chat: ChatPlatformAdapter,
        chatSessions: InMemoryChatSessions,
        projects: ProjectsRepository,
        users: UsersService,
    ) : this(
        scope,
        turns,
        chat,
        chatSessions.chatSubscriptions,
        projects,
        users,
        chatSessions.sessions,
        InMemoryInboxRepository(chatSessions.sessions),
    )

    val inbox =
        Inbox(scope, items, sessions, projects, mapOf(chat.platform to chat)::get) {
            session,
            events,
            adapter,
            steering ->
            turns.run(TurnTrigger.Incoming(session, events, adapter), steering)
        }
    val receive =
        ReceiveChatMessageUsecase(inbox, subscriptions, Projects(projects, chat.platform), users)
}
