package com.github.uncomplexco.sidekick.application.chat

import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.conversation.SessionMessageRole
import com.github.uncomplexco.sidekick.application.turn.ResponseDelivery

interface ChatPlatformAdapter {
    val botUsername: String
    val turn: ChatTurn

    suspend fun loadHistory(conversationId: ConversationId): List<ChatMessage>

    suspend fun loadUserDetails(chatId: String): ChatUserDetails? = null

    suspend fun loadChannelDetails(channelId: String): ChatChannelDetails? = null

    suspend fun ingestFiles(
        conversationId: ConversationId,
        files: List<IncomingChatFile>,
    ): List<IncomingChatFile>
}

data class ChatUserDetails(
    val name: String,
    val email: String?,
    val workspaceId: String? = null,
    val isBot: Boolean? = null,
    val isGuest: Boolean? = null,
)

data class ChatChannelDetails(
    val visibility: ChannelVisibility?,
    val kind: ChannelKind? = null,
    val isShared: Boolean? = null,
    val workspaceId: String? = null,
    val name: String? = null,
)

enum class ChannelKind {
    CHANNEL,
    DM,
    GROUP_DM,
}

enum class ChannelVisibility {
    PUBLIC,
    PRIVATE,
    DIRECT_MESSAGE,
}

interface SlackBackedChatPlatformAdapter : ChatPlatformAdapter {
    val slackApiClient: SlackApiClient
}

interface DiscordBackedChatPlatformAdapter : ChatPlatformAdapter {
    suspend fun loadChannelHistory(
        projectChannelId: String,
        limit: Int,
        cursor: String?,
    ): DiscordChannelHistoryPage

    suspend fun loadThreadHistory(
        projectChannelId: String,
        threadId: String,
        limit: Int,
        cursor: String?,
    ): DiscordThreadHistoryPage
}

data class DiscordChannelHistoryPage(
    val channelId: String,
    val messages: List<DiscordChannelHistoryMessage>,
    val nextCursor: String?,
)

data class DiscordThreadHistoryPage(
    val channelId: String,
    val threadId: String,
    val messages: List<DiscordChannelHistoryMessage>,
    val nextCursor: String?,
)

data class DiscordChannelHistoryMessage(
    val id: String,
    val sentAt: String,
    val userId: String,
    val username: String,
    val isBot: Boolean,
    val text: String,
    val threadId: String?,
)

interface TurnLifecycle {
    fun begin()

    fun progress(text: String? = null)

    suspend fun reportStatus(
        text: String,
        key: String = "status",
        refresh: (() -> String)? = null,
    ) = Unit

    suspend fun reportTodos(progress: TodoProgress, refresh: (() -> TodoProgress)? = null) =
        reportStatus(progress.render(), "todos", refresh?.let { update -> { update().render() } })

    suspend fun reportSubagent(progress: SubagentProgress) = Unit

    fun end()

    suspend fun markProcessing(message: IncomingMessage)

    suspend fun markCompleted(message: IncomingMessage)

    suspend fun markFailed(message: IncomingMessage)
}

data class ChatTurn(
    val delivery: ResponseDelivery,
    val lifecycle: TurnLifecycle,
)

sealed interface ChatDestination {
    val channelId: String

    data class Channel(override val channelId: String) : ChatDestination

    data class Thread(override val channelId: String, val threadId: String) : ChatDestination
}

data class ChatConversationId(
    val channelId: String,
    val threadId: String? = null,
    val platform: ChatPlatform = ChatPlatform.SLACK,
    val kind: ChatConversationKind =
        if (channelId.startsWith("D")) ChatConversationKind.DIRECT_MESSAGE
        else ChatConversationKind.CHANNEL,
) {
    val isDM: Boolean = kind == ChatConversationKind.DIRECT_MESSAGE
    val isThread: Boolean = threadId != null

    fun logLabel(): String =
        when {
            isDM && isThread -> "[DM/$threadId]"
            isDM -> "[DM/$channelId]"
            isThread -> "[#$channelId/$threadId]"
            else -> "[#$channelId]"
        }
}

enum class ChatPlatform {
    SLACK,
    DISCORD,
}

enum class ChatConversationKind {
    CHANNEL,
    DIRECT_MESSAGE,
}

data class ChatMessage(
    val id: String,
    val role: SessionMessageRole,
    val author: MessageAuthor?,
    val text: String,
    val timestamp: Long,
    val files: List<IncomingChatFile>,
)

enum class IncomingMessageType {
    EXPLICIT_MENTION,
    PASSIVE_MESSAGE,
    ASSISTANT_MESSAGE,
}

data class PublishedMessage(
    val messageId: String,
    val timestamp: Long,
)

data class IncomingBatch(
    val conversationId: ChatConversationId,
    val messages: List<IncomingMessage>,
    val messageChats: Map<IncomingMessage, ChatPlatformAdapter> = emptyMap(),
)
