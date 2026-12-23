package com.github.uncomplexco.sidekick.usecases

import com.github.uncomplexco.sidekick.application.chat.ChatConversationId
import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.chat.ChatSubscriptions
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageQueue
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageType
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.core.Projects
import com.github.uncomplexco.sidekick.application.core.UsersService
import com.github.uncomplexco.sidekick.application.turn.DeterministicParticipationClassifier
import com.github.uncomplexco.sidekick.application.utils.Loggers
import org.springframework.stereotype.Component

@Component
class ReceiveChatMessageUsecase(
    private val queue: IncomingMessageQueue,
    private val chatSubscriptions: ChatSubscriptions,
    private val projects: Projects,
    private val users: UsersService,
) {
    suspend fun execute(command: Command): Result {
        val chatId = command.conversationId
        val message = command.message
        val chat = command.chat

        return when (message.type) {
            IncomingMessageType.PASSIVE_MESSAGE -> receivePassive(chatId, message, chat)
            IncomingMessageType.EXPLICIT_MENTION,
            IncomingMessageType.ASSISTANT_MESSAGE -> receiveInvited(chatId, message, chat)
        }
    }

    private suspend fun receivePassive(
        chatId: ChatConversationId,
        message: IncomingMessage,
        chat: ChatPlatformAdapter,
    ): Result {
        if (!chatId.isThread) {
            log.debug("{} ignored passive root message id={}", chatId.logLabel(), message.id)
            return Result.Ignored
        }
        val conversationId = chatSubscriptions.find(chatId)
        if (conversationId == null) {
            log.debug(
                "{} ignored unsubscribed passive message id={}",
                chatId.logLabel(),
                message.id,
            )
            return Result.Ignored
        }

        if (DeterministicParticipationClassifier.isUnsubscribeCommand(message.text)) {
            chatSubscriptions.unsubscribe(chatId)
            runCatching { chat.delivery.deliverUnsubscribedAck() }
            log.info("{} unsubscribed via passive command id={}", chatId.logLabel(), message.id)
            return Result.Unsubscribed
        }

        projects.findOrDiscover(conversationId.channelId, chat)
            ?: return Result.ProjectDiscoveryFailed
        users.record(message.sender, chat)
        queue.enqueue(chatId, conversationId, message, chat)
        return Result.Enqueued(conversationId)
    }

    private suspend fun receiveInvited(
        chatId: ChatConversationId,
        message: IncomingMessage,
        chat: ChatPlatformAdapter,
    ): Result {
        val targetConversationId = resolveInvitedConversationId(chatId, message)
        val subscriptionChatId = chatId.copy(threadId = targetConversationId.threadId)

        if (DeterministicParticipationClassifier.isUnsubscribeCommand(message.text)) {
            chatSubscriptions.unsubscribe(subscriptionChatId)
            runCatching { chat.delivery.deliverUnsubscribedAck() }
            log.info("{} unsubscribed via command id={}", chatId.logLabel(), message.id)
            return Result.Unsubscribed
        }

        val project =
            projects.findOrDiscover(targetConversationId.channelId, chat)
                ?: return Result.ProjectDiscoveryFailed
        val conversationId =
            chatSubscriptions.subscribe(subscriptionChatId, requireNotNull(project.id))
        users.record(message.sender, chat)
        queue.enqueue(chatId, conversationId, message, chat)
        return Result.Enqueued(conversationId)
    }

    private fun resolveInvitedConversationId(
        chatId: ChatConversationId,
        message: IncomingMessage,
    ): ConversationId =
        when (message.type) {
            IncomingMessageType.EXPLICIT_MENTION ->
                if (chatId.isThread) {
                    ConversationId(chatId.channelId, chatId.threadId!!)
                } else {
                    ConversationId(chatId.channelId, message.id)
                }
            IncomingMessageType.ASSISTANT_MESSAGE ->
                ConversationId(
                    channelId = chatId.channelId,
                    threadId =
                        chatId.threadId
                            ?: if (chatId.isDM) ""
                            else error("A channel continuation requires a thread id"),
                )
            IncomingMessageType.PASSIVE_MESSAGE -> error("Passive messages cannot be invited")
        }

    data class Command(
        val conversationId: ChatConversationId,
        val message: IncomingMessage,
        val chat: ChatPlatformAdapter,
    )

    sealed interface Result {
        data class Enqueued(val conversationId: ConversationId) : Result

        data object Unsubscribed : Result

        data object Ignored : Result

        data object ProjectDiscoveryFailed : Result
    }

    companion object {
        private val log = Loggers.TURN_EXECUTOR
    }
}
