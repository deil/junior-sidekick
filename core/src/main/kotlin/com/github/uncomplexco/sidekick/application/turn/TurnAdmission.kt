package com.github.uncomplexco.sidekick.application.turn

import com.github.uncomplexco.sidekick.application.chat.ChatConversationId
import com.github.uncomplexco.sidekick.application.chat.IncomingBatch
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageType
import com.github.uncomplexco.sidekick.application.chat.subscriptionSource
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.core.SubscriptionSource
import com.github.uncomplexco.sidekick.application.utils.Loggers
import com.github.uncomplexco.sidekick.ports.SessionsRepository
import com.github.uncomplexco.sidekick.ports.SubscriptionsRepository
import com.github.uncomplexco.sidekick.ports.TransactionRunner
import java.time.Instant
import org.springframework.stereotype.Component

sealed interface TurnAdmissionDecision {
    data class Admitted(
        val conversationId: ConversationId,
        val seedHistory: Boolean,
        val explicitMention: Boolean,
        val source: SubscriptionSource,
        val invited: Boolean,
    ) : TurnAdmissionDecision

    data object Ignore : TurnAdmissionDecision
}

@Component
class TurnAdmission(
    private val sessionRecords: SessionsRepository,
    private val subscriptions: SubscriptionsRepository,
    private val transactions: TransactionRunner,
) {
    fun admit(batch: IncomingBatch): TurnAdmissionDecision {
        val chatId = batch.conversationId
        val invitations = batch.messages.filter { it.type != IncomingMessageType.PASSIVE_MESSAGE }

        if (invitations.isEmpty()) {
            if (!chatId.isThread) return TurnAdmissionDecision.Ignore
            val message = batch.messages.firstOrNull() ?: return TurnAdmissionDecision.Ignore
            val source = chatId.subscriptionSource(message) ?: return TurnAdmissionDecision.Ignore
            val uid =
                subscriptions.findSessionUids(source).singleOrNull()
                    ?: return TurnAdmissionDecision.Ignore
            return TurnAdmissionDecision.Admitted(
                conversationId = ConversationId.fromLockKey(uid),
                seedHistory = false,
                explicitMention = false,
                source = source,
                invited = false,
            )
        }

        val conversationIds =
            invitations
                .map {
                    if (it.type == IncomingMessageType.EXPLICIT_MENTION)
                        threadOrParent(chatId, it.id)
                    else convert(chatId)
                }
                .distinct()
        require(conversationIds.size == 1) {
            "Inbound batch resolved to multiple conversations: $conversationIds"
        }

        return TurnAdmissionDecision.Admitted(
            conversationId = conversationIds.single(),
            seedHistory =
                chatId.isThread ||
                    invitations.any { it.type == IncomingMessageType.ASSISTANT_MESSAGE },
            explicitMention = invitations.any { it.type == IncomingMessageType.EXPLICIT_MENTION },
            source = requireNotNull(chatId.subscriptionSource(invitations.first())),
            invited = true,
        )
    }

    fun unsubscribe(admitted: TurnAdmissionDecision.Admitted) {
        val uid = admitted.conversationId.lockKey()
        if (subscriptions.unsubscribe(uid, admitted.source)) {
            Loggers.TURN_EXECUTOR.info("Unsubscribed chat session {} from {}", uid, admitted.source)
        }
    }

    suspend fun subscribe(admitted: TurnAdmissionDecision.Admitted, projectId: Long?) {
        val uid = admitted.conversationId.lockKey()
        val (created, subscribed) =
            transactions.inTransaction {
                val created = sessionRecords.insertIfAbsent(uid, projectId, Instant.now())
                created to subscriptions.subscribe(uid, admitted.source)
            }
        if (created)
            Loggers.TURN_EXECUTOR.info("Started chat session {} for project {}", uid, projectId)
        if (subscribed) {
            Loggers.TURN_EXECUTOR.info("Subscribed chat session {} to {}", uid, admitted.source)
        }
    }

    private fun convert(id: ChatConversationId): ConversationId =
        ConversationId(
            channelId = id.channelId,
            threadId =
                id.threadId
                    ?: if (id.isDM) "" else error("A channel continuation requires a thread id"),
        )

    private fun threadOrParent(
        id: ChatConversationId,
        messageId: String,
    ): ConversationId =
        if (id.isThread) {
            convert(id)
        } else {
            ConversationId(id.channelId, messageId)
        }
}
