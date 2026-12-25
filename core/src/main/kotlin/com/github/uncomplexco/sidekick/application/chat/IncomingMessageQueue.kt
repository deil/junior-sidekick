package com.github.uncomplexco.sidekick.application.chat

import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.ports.IncomingMessagesRepository
import com.github.uncomplexco.sidekick.ports.PendingIncomingMessage
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

sealed interface SteeringInput {
    data class Messages(val events: List<ChatMessageEvent>) : SteeringInput

    data object StopRequested : SteeringInput
}

fun interface SteeringInbox {
    suspend fun drain(): SteeringInput

    fun stopRequested(): Boolean = false
}

class IncomingMessageQueue(
    private val scope: SidekickCoroutineScope,
    private val messages: IncomingMessagesRepository,
    private val findChat: (ChatPlatform) -> ChatPlatformAdapter?,
    private val handleBatch:
        suspend (
            ConversationId,
            List<ChatMessageEvent>,
            ChatPlatformAdapter,
            SteeringInbox,
        ) -> Unit,
) {
    private val activeConsumers = mutableMapOf<String, ConsumerState>()
    private val mutex = Mutex()

    suspend fun enqueue(
        chatConversationId: ChatConversationId,
        conversationId: ConversationId,
        message: IncomingMessage,
        projectPlatform: ChatPlatform,
    ): Boolean {
        log.debug(
            "{} @{}: {}",
            chatConversationId.logLabel(),
            message.sender.username,
            message.text,
        )

        val key = batchKeyFor(chatConversationId, message)
        val sessionUid = conversationId.lockKey()

        return mutex.withLock {
            if (
                activeConsumers.values.any { consumer ->
                    consumer.stopRequested &&
                        consumer.replyKey.matches(key.conversationId, key.threadId)
                }
            ) {
                return@withLock false
            }
            messages.append(key, message)
            val active = activeConsumers[sessionUid]
            val consumer = active ?: ConsumerState(key)
            consumer.pendingKeys += key
            if (active == null) {
                activeConsumers[sessionUid] = consumer
                startQueueConsumer(conversationId, projectPlatform, consumer)
            }
            true
        }
    }

    suspend fun requestStop(conversationId: ChatConversationId) {
        mutex.withLock {
            activeConsumers.values.forEach { consumer ->
                val stopsActiveTurn =
                    consumer.replyKey.matches(conversationId, conversationId.threadId)
                val discarded =
                    consumer.pendingKeys.filterTo(mutableSetOf()) {
                        it.matches(conversationId, conversationId.threadId)
                    }
                if (stopsActiveTurn) {
                    consumer.stopRequested = true
                    discarded += consumer.replyKey
                }
                if (discarded.isNotEmpty()) {
                    messages.drain(discarded)
                    consumer.pendingKeys.removeAll(discarded)
                    log.info("{} stop requested", conversationId.logLabel())
                }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun startQueueConsumer(
        conversationId: ConversationId,
        projectPlatform: ChatPlatform,
        consumer: ConsumerState,
    ) {
        val sessionUid = conversationId.lockKey()
        log.info("{} acquired queue consumer", sessionUid)
        scope.launch(Dispatchers.Default) {
            try {
                val chat = findChat(projectPlatform)
                if (chat == null) {
                    log.error(
                        "{} cannot process pending messages: no chat adapter for {}",
                        sessionUid,
                        projectPlatform,
                    )
                    return@launch
                }
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val batch = mutex.withLock {
                        val pending = drainPending(consumer)
                        if (pending.isEmpty()) {
                            activeConsumers.remove(sessionUid)
                            log.info("{} released queue consumer", sessionUid)
                            return@launch
                        }
                        consumer.replyKey = pending.first().key
                        consumer.stopRequested = false
                        pending
                    }
                    val active = AtomicBoolean(true)
                    val inbox =
                        object : SteeringInbox {
                            override fun stopRequested(): Boolean {
                                check(active.get()) { "Steering inbox is no longer active" }
                                return consumer.stopRequested
                            }

                            override suspend fun drain(): SteeringInput = mutex.withLock {
                                check(active.get()) { "Steering inbox is no longer active" }
                                if (consumer.stopRequested)
                                    return@withLock SteeringInput.StopRequested

                                SteeringInput.Messages(drainPending(consumer).map { it.toEvent() })
                            }
                        }

                    try {
                        currentCoroutineContext().ensureActive()
                        handleBatch(conversationId, batch.map { it.toEvent() }, chat, inbox)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        log.error(
                            "{} failed to process batch",
                            sessionUid,
                            error,
                        )
                    } finally {
                        active.set(false)
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    mutex.withLock {
                        if (activeConsumers.remove(sessionUid, consumer)) {
                            log.info("{} queue consumer stopped", sessionUid)
                        }
                    }
                }
            }
        }
    }

    private suspend fun drainPending(consumer: ConsumerState): List<PendingIncomingMessage> {
        val pending = messages.drain(consumer.pendingKeys)
        consumer.pendingKeys.clear()
        return pending
    }

    private fun PendingIncomingMessage.toEvent(): ChatMessageEvent =
        ChatMessageEvent(key.conversationId.channelId, key.conversationId.threadId, message)

    private fun BatchKey.matches(chat: ChatConversationId, threadId: String?): Boolean =
        conversationId.platform == chat.platform &&
            conversationId.channelId == chat.channelId &&
            this.threadId == threadId

    private class ConsumerState(var replyKey: BatchKey) {
        val pendingKeys = mutableSetOf<BatchKey>()
        @Volatile var stopRequested = false
    }

    companion object {
        private val log = LoggerFactory.getLogger("sidekick.session-messages-queue")
    }
}

internal fun batchKeyFor(
    conversationId: ChatConversationId,
    message: IncomingMessage,
): BatchKey =
    if (
        conversationId.isThread ||
            (conversationId.platform == ChatPlatform.DISCORD && conversationId.isDM)
    ) {
        BatchKey.Thread(conversationId)
    } else {
        BatchKey.Single(conversationId, message.id)
    }

sealed interface BatchKey {
    val conversationId: ChatConversationId
    val threadId: String

    data class Thread(override val conversationId: ChatConversationId) : BatchKey {
        override val threadId: String
            get() = conversationId.threadId.orEmpty()
    }

    data class Single(
        override val conversationId: ChatConversationId,
        override val threadId: String,
    ) : BatchKey
}
