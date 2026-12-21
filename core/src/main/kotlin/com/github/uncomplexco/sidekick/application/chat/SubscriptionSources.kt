package com.github.uncomplexco.sidekick.application.chat

import com.github.uncomplexco.sidekick.application.core.SubscriptionSource

fun ChatConversationId.subscriptionSource(message: IncomingMessage): SubscriptionSource? =
    when (platform) {
        ChatPlatform.SLACK -> {
            val sourceThreadId =
                threadId
                    ?: if (isDM && message.type == IncomingMessageType.ASSISTANT_MESSAGE) ""
                    else message.id
            SubscriptionSource("slack:Thread", "$channelId:$sourceThreadId")
        }
        ChatPlatform.DISCORD ->
            if (isDM) {
                SubscriptionSource("discord:DM", channelId)
            } else {
                val sourceThreadId =
                    threadId
                        ?: message.id.takeIf {
                            message.type == IncomingMessageType.EXPLICIT_MENTION
                        }
                sourceThreadId?.let { SubscriptionSource("discord:Thread", it) }
            }
    }
