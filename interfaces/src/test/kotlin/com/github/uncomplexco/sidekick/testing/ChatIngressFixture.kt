package com.github.uncomplexco.sidekick.testing

import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.chat.ChatSubscriptions
import com.github.uncomplexco.sidekick.application.core.Projects
import com.github.uncomplexco.sidekick.application.core.UsersService
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.application.turn.TurnCoordinator
import com.github.uncomplexco.sidekick.usecases.ReceiveChatMessageUsecase

internal class ChatIngressFixture(
    scope: SidekickCoroutineScope,
    turns: TurnCoordinator,
    chat: ChatPlatformAdapter,
    subscriptions: ChatSubscriptions,
    projects: Projects,
    users: UsersService,
) {
    val queue = incomingMessageQueue(scope, turns, InMemoryIncomingMessagesRepository(), chat)
    val receive = ReceiveChatMessageUsecase(queue, subscriptions, projects, users)
}
