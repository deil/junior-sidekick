package com.github.uncomplexco.sidekick.application.chat

import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.application.turn.TurnCoordinator
import com.github.uncomplexco.sidekick.application.turn.TurnTrigger
import com.github.uncomplexco.sidekick.ports.IncomingMessagesRepository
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
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component

sealed interface SteeringInput {
    data class Messages(val messages: List<IncomingMessage>) : SteeringInput

    data object StopRequested : SteeringInput
}

fun interface SteeringInbox {
    suspend fun drain(): SteeringInput

    fun stopRequested(): Boolean = false
}

@Component
class IncomingMessageQueue
internal constructor(
    private val scope: SidekickCoroutineScope,
    private val messages: IncomingMessagesRepository,
    private val handleBatch:
        suspend (ConversationId, IncomingBatch, ChatPlatformAdapter, SteeringInbox) -> Unit,
) {
    @Autowired
    constructor(
        scope: SidekickCoroutineScope,
        turnCoordinator: TurnCoordinator,
        messages: IncomingMessagesRepository,
    ) : this(
        scope,
        messages,
        { conversationId, batch, chat, inbox ->
            turnCoordinator.run(TurnTrigger.Incoming(conversationId, batch, chat), inbox)
        },
    )

    private val activeConsumers = mutableMapOf<BatchKey, ConsumerState>()
    private val mutex = Mutex()

    suspend fun enqueue(
        chatConversationId: ChatConversationId,
        conversationId: ConversationId,
        message: IncomingMessage,
        chat: ChatPlatformAdapter,
    ): Boolean {
        log.debug(
            "{} @{}: {}",
            chatConversationId.logLabel(),
            message.sender.username,
            message.text,
        )

        val key = batchKeyFor(chatConversationId, message)

        return mutex.withLock {
            if (
                activeConsumers.any { (owned, consumer) ->
                    consumer.stopRequested &&
                        owned.matches(
                            key.conversationId.channelId,
                            key.conversationId.platform,
                            key.threadId,
                        )
                }
            ) {
                return@withLock false
            }
            messages.append(key, message)
            if (!activeConsumers.containsKey(key)) {
                val consumer = ConsumerState(conversationId, chat)
                activeConsumers[key] = consumer
                startQueueConsumer(key, consumer)
            }
            true
        }
    }

    suspend fun requestStop(conversationId: ChatConversationId) {
        mutex.withLock {
            activeConsumers
                .filterKeys {
                    it.matches(
                        conversationId.channelId,
                        conversationId.platform,
                        conversationId.threadId,
                    )
                }
                .forEach { (key, consumer) ->
                    consumer.stopRequested = true
                    messages.drain(key)
                    log.info("{} stop requested", key.conversationId.logLabel())
                }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun startQueueConsumer(key: BatchKey, consumer: ConsumerState) {
        log.info("{} acquired queue consumer", key.conversationId.logLabel())
        scope.launch(Dispatchers.Default) {
            try {
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val batch = mutex.withLock {
                        val pending = messages.drain(key)
                        if (pending.isEmpty()) {
                            activeConsumers.remove(key)
                            log.info(
                                "{} released queue consumer",
                                key.conversationId.logLabel(),
                            )
                            return@launch
                        }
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
                                if (consumer.stopRequested) SteeringInput.StopRequested
                                else SteeringInput.Messages(messages.drain(key))
                            }
                        }

                    try {
                        currentCoroutineContext().ensureActive()
                        handleBatch(
                            consumer.conversationId,
                            IncomingBatch(key.conversationId, batch),
                            consumer.chat,
                            inbox,
                        )
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        log.error(
                            "{} failed to process batch",
                            key.conversationId.logLabel(),
                            error,
                        )
                    } finally {
                        active.set(false)
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    mutex.withLock {
                        if (activeConsumers.remove(key, consumer)) {
                            log.info("{} queue consumer stopped", key.conversationId.logLabel())
                        }
                    }
                }
            }
        }
    }

    private fun BatchKey.matches(
        channelId: String,
        platform: ChatPlatform,
        threadId: String?,
    ): Boolean =
        conversationId.platform == platform &&
            conversationId.channelId == channelId &&
            this.threadId == threadId

    private class ConsumerState(
        val conversationId: ConversationId,
        val chat: ChatPlatformAdapter,
    ) {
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
