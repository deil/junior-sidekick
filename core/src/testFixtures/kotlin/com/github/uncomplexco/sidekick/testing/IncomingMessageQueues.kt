package com.github.uncomplexco.sidekick.testing

import com.github.uncomplexco.sidekick.application.chat.ChatMessageEvent
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageQueue
import com.github.uncomplexco.sidekick.application.chat.SteeringInbox
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.application.turn.TurnCoordinator
import com.github.uncomplexco.sidekick.application.turn.TurnTrigger
import com.github.uncomplexco.sidekick.ports.IncomingMessagesRepository

fun incomingMessageQueue(
    scope: SidekickCoroutineScope,
    messages: IncomingMessagesRepository,
    handleBatch: suspend (ConversationId, List<ChatMessageEvent>, SteeringInbox) -> Unit,
): IncomingMessageQueue =
    IncomingMessageQueue(
        scope,
        messages,
        findChat = ChatPlatform.entries.associateWith { StubChatAdapter(platform = it) }::get,
    ) { session, events, _, inbox ->
        handleBatch(session, events, inbox)
    }

fun incomingMessageQueue(
    scope: SidekickCoroutineScope,
    coordinator: TurnCoordinator,
    messages: IncomingMessagesRepository,
    chat: ChatPlatformAdapter,
): IncomingMessageQueue =
    IncomingMessageQueue(
        scope,
        messages,
        findChat = mapOf(chat.platform to chat)::get,
    ) { session, events, adapter, inbox ->
        coordinator.run(TurnTrigger.Incoming(session, events, adapter), inbox)
    }
