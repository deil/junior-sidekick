package com.github.uncomplexco.sidekick.application.chat

import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.core.SubscriptionSource
import com.github.uncomplexco.sidekick.application.utils.Loggers
import com.github.uncomplexco.sidekick.ports.SessionsRepository
import com.github.uncomplexco.sidekick.ports.SubscriptionsRepository
import com.github.uncomplexco.sidekick.ports.TransactionRunner
import java.time.Instant
import org.springframework.stereotype.Component

@Component
class ChatSubscriptions(
    private val sessionRecords: SessionsRepository,
    private val subscriptions: SubscriptionsRepository,
    private val transactions: TransactionRunner,
) {
    fun find(chatId: ChatConversationId): ConversationId? {
        val source = chatId.subscriptionSource() ?: return null
        return findUid(source)?.let(ConversationId::fromLockKey)
    }

    suspend fun subscribe(chatId: ChatConversationId, projectId: Long): ConversationId {
        val source = requireNotNull(chatId.subscriptionSource())
        val conversationId = ConversationId(chatId.channelId, chatId.threadId.orEmpty())
        val uid = conversationId.lockKey()
        val (created, subscribed) =
            transactions.inTransaction {
                val created = sessionRecords.insertIfAbsent(uid, projectId, Instant.now())
                created to subscriptions.subscribe(uid, source)
            }

        if (created)
            Loggers.TURN_EXECUTOR.info("Started chat session {} for project {}", uid, projectId)
        if (subscribed) {
            Loggers.TURN_EXECUTOR.info("Subscribed chat session {} to {}", uid, source)
        }
        return conversationId
    }

    suspend fun unsubscribe(chatId: ChatConversationId): Boolean {
        val source = chatId.subscriptionSource() ?: return false
        val uid = findUid(source) ?: return false

        val removed = subscriptions.unsubscribe(uid, source)
        if (removed) {
            Loggers.TURN_EXECUTOR.info("Unsubscribed chat session {} from {}", uid, source)
        }
        return removed
    }

    private fun findUid(source: SubscriptionSource): String? =
        subscriptions.findSessionUids(source).singleOrNull()

    private fun ChatConversationId.subscriptionSource(): SubscriptionSource? {
        val sourceThreadId = threadId ?: if (isDM) "" else return null
        return when (platform) {
            ChatPlatform.SLACK -> SubscriptionSource("slack:Thread", "$channelId:$sourceThreadId")
            ChatPlatform.DISCORD ->
                if (isDM) SubscriptionSource("discord:DM", channelId)
                else SubscriptionSource("discord:Thread", sourceThreadId)
        }
    }
}
