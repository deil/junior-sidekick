package com.github.uncomplexco.sidekick.adapters.slack

import com.github.uncomplexco.sidekick.application.chat.ChatUserDetails
import com.github.uncomplexco.sidekick.application.chat.SlackApiClient
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

internal val usernamesCache = ConcurrentHashMap<String, MessageAuthor>()

internal suspend fun loadSlackUserDetails(
    slackApiClient: SlackApiClient,
    chatId: String,
): ChatUserDetails? {
    val user =
        try {
            slackApiClient.userInfo(chatId).user ?: return null
        } catch (_: IOException) {
            return null
        }

    val email = user.email?.takeIf { it.isNotBlank() }

    val name =
        user.realName?.takeIf { it.isNotBlank() }
            ?: user.displayName?.takeIf { it.isNotBlank() }
            ?: user.username?.takeIf { it.isNotBlank() }
            ?: chatId

    return ChatUserDetails(
        name = name,
        email = email,
        workspaceId = user.workspaceId?.takeIf { it.isNotBlank() },
        isBot = user.isBot,
        isGuest = user.isGuest,
    )
}

internal suspend fun toMessageAuthor(
    userId: String,
    slackApiClient: SlackApiClient,
): MessageAuthor {
    usernamesCache[userId]?.let {
        return it
    }

    val user = slackApiClient.userInfo(userId).user ?: return MessageAuthor(userId, null)
    val fullName = user.normalizedDisplayName?.takeIf { it.isNotBlank() } ?: user.realName
    val author = MessageAuthor(username = userId, fullName = fullName)

    return usernamesCache.putIfAbsent(userId, author) ?: author
}
