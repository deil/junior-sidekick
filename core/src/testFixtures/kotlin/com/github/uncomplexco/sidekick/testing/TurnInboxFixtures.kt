package com.github.uncomplexco.sidekick.testing

import com.github.uncomplexco.sidekick.application.chat.ChatConversationId
import com.github.uncomplexco.sidekick.application.chat.ChatMessageEvent
import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapterFactory
import com.github.uncomplexco.sidekick.application.chat.Inbox
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.core.Project
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.application.turn.TurnCoordinator
import com.github.uncomplexco.sidekick.ports.InboxItem
import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement

fun testInbox(
    scope: SidekickCoroutineScope,
    coordinator: TurnCoordinator,
    chat: ChatPlatformAdapter,
    vararg conversations: ConversationId,
    handleBatch: suspend (ConversationId, List<InboxItem>, ChatPlatformAdapter, Inbox) -> Unit =
        { id, items, adapter, inbox ->
            coordinator.runIncoming(id, items, adapter.platform, inbox)
        },
): Inbox {
    val projects = InMemoryProjectsRepository()
    projects.addIfAbsent(
        Project(
            "project",
            chat.platform,
            "Project",
            conversations.first().channelId,
            Instant.EPOCH,
        )
    )
    val projectId = checkNotNull(projects.findByUid("project")?.id)
    val sessions = InMemorySessionsRepository()
    conversations.forEach { sessions.insert(it.lockKey(), projectId, Instant.EPOCH) }
    return Inbox(
        scope,
        InMemoryInboxRepository(sessions),
        sessions,
        projects,
        chatAdapters = ChatPlatformAdapterFactory(listOf(chat)),
        handleBatch = handleBatch,
    )
}

suspend fun Inbox.enqueue(
    id: ConversationId,
    message: IncomingMessage,
    source: ChatConversationId = ChatConversationId(id.channelId, id.threadId),
): Boolean =
    enqueue(
        id.lockKey(),
        ChatMessageEvent.INBOX_TYPE,
        Json.encodeToJsonElement(ChatMessageEvent(source.channelId, source.threadId, message)),
    )
