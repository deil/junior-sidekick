package com.github.uncomplexco.sidekick.testing

import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.chat.IncomingBatch
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageQueue
import com.github.uncomplexco.sidekick.application.chat.SteeringInbox
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.ports.IncomingMessagesRepository

fun incomingMessageQueue(
    scope: SidekickCoroutineScope,
    messages: IncomingMessagesRepository,
    handleBatch:
        suspend (ConversationId, IncomingBatch, ChatPlatformAdapter, SteeringInbox) -> Unit,
): IncomingMessageQueue = IncomingMessageQueue(scope, messages, handleBatch)
