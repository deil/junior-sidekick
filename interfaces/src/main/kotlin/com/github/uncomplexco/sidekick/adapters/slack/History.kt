package com.github.uncomplexco.sidekick.adapters.slack

import com.github.uncomplexco.sidekick.application.chat.ChatMessage
import com.github.uncomplexco.sidekick.application.chat.SlackApiClient
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.conversation.SessionMessageRole
import com.github.uncomplexco.sidekick.application.utils.Loggers
import com.slack.api.methods.MethodsClient

internal suspend fun loadThreadHistory(
    client: MethodsClient,
    route: SlackMessageRoute,
    conversationId: ConversationId,
    fileIngestor: SlackFileIngestor,
    slackApiClient: SlackApiClient,
): List<ChatMessage> {
    val threadTs = route.conversation.threadId ?: return emptyList()
    val response = client.conversationsReplies { req ->
        req.channel(route.conversation.channelId)
        req.ts(threadTs)
    }

    if (!response.isOk) {
        Loggers.SLACK.warn(
            "Slack thread history load rejected for {} in {}",
            threadTs,
            route.conversation.channelId,
        )
        return emptyList()
    }

    val messages =
        response.messages.orEmpty().mapNotNull {
            val text = it.text.trim()
            if (it.ts == route.messageTs) return@mapNotNull null

            val files =
                fileIngestor.ingest(
                    conversationId,
                    incomingChatFiles(it.files, it.attachments),
                    summarizeImages = false,
                )
            if (text.isBlank() && files.isEmpty()) return@mapNotNull null

            val botMessage =
                (it.user != null && it.user == route.botUserId) ||
                    (it.botId != null && it.botId == route.botId)
            val author =
                when {
                    botMessage -> null
                    it.botId != null ->
                        MessageAuthor(
                            username = it.user ?: it.botId,
                            fullName = it.botProfile?.name ?: it.username ?: it.botId,
                        )
                    else -> toMessageAuthor(it.user, slackApiClient)
                }

            return@mapNotNull ChatMessage(
                id = it.ts,
                role = if (botMessage) SessionMessageRole.ASSISTANT else SessionMessageRole.USER,
                author = author,
                text = text,
                timestamp = slackTsToMillis(it.ts),
                files = files,
            )
        }
    Loggers.SLACK.info(
        "Loaded {} Slack history messages for thread {} in {}",
        messages.size,
        threadTs,
        route.conversation.channelId,
    )
    return messages
}
