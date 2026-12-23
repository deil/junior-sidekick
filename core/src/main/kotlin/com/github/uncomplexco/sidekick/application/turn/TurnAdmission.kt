package com.github.uncomplexco.sidekick.application.turn

import com.github.uncomplexco.sidekick.application.chat.ChatConversationId
import com.github.uncomplexco.sidekick.application.chat.ChatSubscriptions
import com.github.uncomplexco.sidekick.application.chat.IncomingBatch
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageType
import com.github.uncomplexco.sidekick.application.conversation.ConversationId

sealed interface TurnAdmissionDecision {
    data class Admitted(
        val conversationId: ConversationId,
        val seedHistory: Boolean,
        val explicitMention: Boolean,
        val subscriptionChatId: ChatConversationId,
        val invited: Boolean,
    ) : TurnAdmissionDecision

    data object Ignore : TurnAdmissionDecision
}

class TurnAdmission(private val chatSubscriptions: ChatSubscriptions) {
    fun admit(batch: IncomingBatch): TurnAdmissionDecision {
        val chatId = batch.conversationId
        val invitations = batch.messages.filter { it.type != IncomingMessageType.PASSIVE_MESSAGE }

        if (invitations.isEmpty()) {
            if (!chatId.isThread || batch.messages.isEmpty()) return TurnAdmissionDecision.Ignore
            val conversationId =
                chatSubscriptions.find(chatId) ?: return TurnAdmissionDecision.Ignore
            return TurnAdmissionDecision.Admitted(
                conversationId = conversationId,
                seedHistory = false,
                explicitMention = false,
                subscriptionChatId = chatId,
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

        val conversationId = conversationIds.single()
        return TurnAdmissionDecision.Admitted(
            conversationId = conversationId,
            seedHistory =
                chatId.isThread ||
                    invitations.any { it.type == IncomingMessageType.ASSISTANT_MESSAGE },
            explicitMention = invitations.any { it.type == IncomingMessageType.EXPLICIT_MENTION },
            subscriptionChatId = chatId.copy(threadId = conversationId.threadId),
            invited = true,
        )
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
