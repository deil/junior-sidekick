package com.github.uncomplexco.sidekick.usecases

import com.github.uncomplexco.sidekick.application.chat.ChatChannelDetails
import com.github.uncomplexco.sidekick.application.chat.ChatConversationId
import com.github.uncomplexco.sidekick.application.chat.ChatMessageEvent
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.chat.ChatSubscriptions
import com.github.uncomplexco.sidekick.application.chat.Inbox
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageType
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.core.Projects
import com.github.uncomplexco.sidekick.application.core.UsersService
import com.github.uncomplexco.sidekick.application.turn.TurnFactory
import com.github.uncomplexco.sidekick.application.utils.Loggers
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import org.springframework.stereotype.Component

private val UNSUBSCRIBE_COMMAND_RE =
    Regex(
        "\\b(?:unsubscribe|stop (?:replying|responding|participating|watching)|(?:mute|leave) this thread|don't (?:reply|participate|watch))\\b",
        RegexOption.IGNORE_CASE,
    )

@Component
class ReceiveChatMessageUsecase(
    private val inbox: Inbox,
    private val chatSubscriptions: ChatSubscriptions,
    private val projects: Projects,
    private val users: UsersService,
    private val turnFactory: TurnFactory,
) {
    suspend fun execute(command: Command): Result {
        val chatId = command.conversationId
        val message = command.message
        val chat = command.chat
        val target = resolveTarget(chatId, message) ?: return Result.Ignored
        if (
            message.type == IncomingMessageType.EXPLICIT_MENTION &&
                UNSUBSCRIBE_COMMAND_RE.containsMatchIn(message.text)
        ) {
            unsubscribe(chatId, target.subscriptionChatId, command.event)
            return Result.Unsubscribed
        }

        val targetChannel = target.conversationId.channelId
        val channelDetails = command.channelDetails.takeIf { chatId.channelId == targetChannel }
        val project =
            projects.findOrDiscover(targetChannel, chat, channelDetails)
                ?: return Result.ProjectDiscoveryFailed
        val conversationId =
            if (target.invited) {
                chatSubscriptions.subscribe(target.subscriptionChatId, requireNotNull(project.id))
            } else {
                target.conversationId
            }

        users.record(message.sender, chat)
        val enqueued =
            inbox.enqueue(
                conversationId.lockKey(),
                ChatMessageEvent.INBOX_TYPE,
                Json.encodeToJsonElement(command.event),
            )
        return if (enqueued) Result.Enqueued(conversationId) else Result.Ignored
    }

    private fun resolveTarget(chatId: ChatConversationId, message: IncomingMessage): Target? =
        when (message.type) {
            IncomingMessageType.PASSIVE_MESSAGE -> {
                if (!chatId.isThread) {
                    log.debug(
                        "{} ignored passive root message id={}",
                        chatId.logLabel(),
                        message.id,
                    )
                    null
                } else {
                    val conversationId = chatSubscriptions.find(chatId)
                    if (conversationId == null) {
                        log.debug(
                            "{} ignored unsubscribed passive message id={}",
                            chatId.logLabel(),
                            message.id,
                        )
                        null
                    } else {
                        Target(conversationId, chatId, invited = false)
                    }
                }
            }
            IncomingMessageType.EXPLICIT_MENTION -> {
                val threadId = if (chatId.isThread) chatId.threadId!! else message.id
                Target(
                    conversationId = ConversationId(chatId.channelId, threadId),
                    subscriptionChatId = chatId.copy(threadId = threadId),
                    invited = true,
                )
            }
            IncomingMessageType.ASSISTANT_MESSAGE -> {
                val threadId =
                    chatId.threadId
                        ?: when {
                            !chatId.isDM -> error("A channel continuation requires a thread id")
                            chatId.platform == ChatPlatform.SLACK -> message.id
                            else -> ""
                        }
                Target(
                    conversationId = ConversationId(chatId.channelId, threadId),
                    subscriptionChatId = chatId.copy(threadId = threadId),
                    invited = true,
                )
            }
        }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun unsubscribe(
        chatId: ChatConversationId,
        subscriptionChatId: ChatConversationId,
        event: ChatMessageEvent,
    ) {
        chatSubscriptions.unsubscribe(subscriptionChatId)
        log.info("{} unsubscribed via command id={}", chatId.logLabel(), event.message.id)
        try {
            turnFactory.replyDelivery(chatId.platform, event).deliverUnsubscribedAck()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            log.warn(
                "{} failed to deliver unsubscribe acknowledgement id={}",
                chatId.logLabel(),
                event.message.id,
                error,
            )
        }
    }

    private data class Target(
        val conversationId: ConversationId,
        val subscriptionChatId: ChatConversationId,
        val invited: Boolean,
    )

    data class Command(
        val conversationId: ChatConversationId,
        val message: IncomingMessage,
        val chat: ChatPlatformAdapter,
        val channelDetails: ChatChannelDetails? = null,
    ) {
        val event: ChatMessageEvent
            get() = ChatMessageEvent(conversationId.channelId, conversationId.threadId, message)
    }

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
