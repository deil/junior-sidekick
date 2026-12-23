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
    data class Messages(
        val messages: List<IncomingMessage>,
        val messageChats: Map<IncomingMessage, ChatPlatformAdapter> = emptyMap(),
    ) : SteeringInput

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

    private val activeConsumers = mutableMapOf<String, ConsumerState>()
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
            val id = messages.append(key, message)
            val active = activeConsumers[sessionUid]
            val consumer = active ?: ConsumerState(key)
            consumer.pendingChats.getOrPut(key) { mutableMapOf() }[id] = chat
            if (active == null) {
                activeConsumers[sessionUid] = consumer
                startQueueConsumer(conversationId, consumer)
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
                    consumer.pendingChats.keys.filterTo(mutableSetOf()) {
                        it.matches(conversationId, conversationId.threadId)
                    }
                if (stopsActiveTurn) {
                    consumer.stopRequested = true
                    discarded += consumer.replyKey
                }
                if (discarded.isNotEmpty()) {
                    messages.drain(discarded)
                    consumer.pendingChats.keys.removeAll(discarded)
                    log.info("{} stop requested", conversationId.logLabel())
                }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun startQueueConsumer(conversationId: ConversationId, consumer: ConsumerState) {
        val sessionUid = conversationId.lockKey()
        log.info("{} acquired queue consumer", sessionUid)
        scope.launch(Dispatchers.Default) {
            try {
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

                                val pending = drainPending(consumer)
                                SteeringInput.Messages(
                                    pending.map { it.message },
                                    pending.associate { it.message to it.chat },
                                )
                            }
                        }

                    try {
                        currentCoroutineContext().ensureActive()
                        val first = batch.first()
                        handleBatch(
                            conversationId,
                            IncomingBatch(
                                first.key.conversationId,
                                batch.map { it.message },
                                batch.associate { it.message to it.chat },
                            ),
                            first.chat,
                            inbox,
                        )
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

    private suspend fun drainPending(consumer: ConsumerState): List<QueuedInput> {
        val chats = consumer.pendingChats
        val pending =
            messages.drain(chats.keys).map { row ->
                val byId = chats.getValue(row.key)
                // An existing row can be drained when live input supplies its legacy key's context.
                QueuedInput(row.key, row.message, byId[row.id] ?: byId.values.first())
            }
        chats.clear()
        return pending
    }

    private fun BatchKey.matches(chat: ChatConversationId, threadId: String?): Boolean =
        conversationId.platform == chat.platform &&
            conversationId.channelId == chat.channelId &&
            this.threadId == threadId

    private class ConsumerState(var replyKey: BatchKey) {
        val pendingChats = mutableMapOf<BatchKey, MutableMap<Long, ChatPlatformAdapter>>()
        @Volatile var stopRequested = false
    }

    private data class QueuedInput(
        val key: BatchKey,
        val message: IncomingMessage,
        val chat: ChatPlatformAdapter,
    )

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
