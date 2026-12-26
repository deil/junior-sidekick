package com.github.uncomplexco.sidekick.application.chat

import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.ports.InboxRepository
import com.github.uncomplexco.sidekick.ports.ProjectsRepository
import com.github.uncomplexco.sidekick.ports.SessionsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.slf4j.LoggerFactory

class Inbox(
    private val scope: SidekickCoroutineScope,
    private val items: InboxRepository,
    private val sessions: SessionsRepository,
    private val projects: ProjectsRepository,
    private val findChat: (ChatPlatform) -> ChatPlatformAdapter?,
    private val handleBatch:
        suspend (
            ConversationId,
            List<ChatMessageEvent>,
            ChatPlatformAdapter,
            SteeringInbox,
        ) -> Unit,
) {
    // Serialize storage operations and ownership changes; never hold the lock across a turn.
    private val mutex = Mutex()
    private val consumers = mutableMapOf<String, Consumer>()

    /** Returns false while stopping or for unsupported event types. Invalid payloads throw. */
    suspend fun enqueue(sessionUid: String, type: String, payload: JsonElement): Boolean =
        mutex.withLock {
            if (type != CHAT_MESSAGE || consumers[sessionUid]?.turn?.stopping == true) {
                return@withLock false
            }
            Json.decodeFromJsonElement(ChatMessageEvent.serializer(), payload)

            items.enqueue(sessionUid, type, payload)
            log.info("{} enqueued {}", sessionUid, type)
            wakeLocked(sessionUid)
            true
        }

    suspend fun wake(sessionUid: String) {
        mutex.withLock { wakeLocked(sessionUid) }
    }

    suspend fun requestStop(sessionUid: String) {
        mutex.withLock {
            val consumer = consumers[sessionUid] ?: return
            val turn = consumer.turn
            turn?.stopping = true
            val discarded = items.drain(sessionUid)
            if (turn != null || discarded.isNotEmpty()) {
                log.info(
                    "{} stop requested; discarded {} pending items",
                    sessionUid,
                    discarded.size,
                )
            }
        }
    }

    private fun wakeLocked(sessionUid: String) {
        if (sessionUid in consumers) return

        val consumer = Consumer()
        consumers[sessionUid] = consumer
        scope.launch { consume(sessionUid, consumer) }
    }

    private suspend fun consume(sessionUid: String, consumer: Consumer) {
        try {
            val platform =
                withContext(Dispatchers.IO) {
                    sessions.findByUid(sessionUid)?.projectId?.let(projects::findById)?.adapter
                }
            val chat = platform?.let(findChat)
            if (chat == null) {
                log.warn(
                    "{} cannot process pending chat input: no adapter for {}",
                    sessionUid,
                    platform,
                )
                return
            }
            val conversationId = ConversationId.fromLockKey(sessionUid)

            while (true) {
                val (batch, turn) =
                    mutex.withLock {
                        val pending = drainMessages(sessionUid)
                        if (pending.isEmpty()) {
                            consumers.remove(sessionUid)
                            return
                        }
                        val steering = TurnSteering(sessionUid)
                        consumer.turn = steering
                        pending to steering
                    }

                runBatch(conversationId, batch, chat, turn, consumer)
            }
        } finally {
            withContext(NonCancellable) {
                mutex.withLock { consumers.remove(sessionUid, consumer) }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun runBatch(
        conversationId: ConversationId,
        batch: List<ChatMessageEvent>,
        chat: ChatPlatformAdapter,
        turn: TurnSteering,
        consumer: Consumer,
    ) {
        try {
            currentCoroutineContext().ensureActive()
            log.info("{} dispatching {} chat messages", conversationId.lockKey(), batch.size)
            handleBatch(conversationId, batch, chat, turn)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            log.error("{} failed to process batch", conversationId.lockKey(), error)
        } finally {
            withContext(NonCancellable) {
                mutex.withLock {
                    turn.active = false
                    consumer.turn = null
                }
            }
        }
    }

    private suspend fun drainMessages(sessionUid: String): List<ChatMessageEvent> {
        currentCoroutineContext().ensureActive()
        return items.drain(sessionUid).map {
            check(it.type == CHAT_MESSAGE) { "Unsupported inbox item type: ${it.type}" }
            Json.decodeFromJsonElement(ChatMessageEvent.serializer(), it.payload)
        }
    }

    private class Consumer {
        var turn: TurnSteering? = null
    }

    private inner class TurnSteering(private val sessionUid: String) : SteeringInbox {
        @Volatile var active = true
        @Volatile var stopping = false

        override fun stopRequested(): Boolean {
            check(active) { "Steering inbox is no longer active" }
            return stopping
        }

        override suspend fun drain(): SteeringInput = mutex.withLock {
            if (stopRequested()) SteeringInput.StopRequested
            else SteeringInput.Messages(drainMessages(sessionUid))
        }
    }

    companion object {
        const val CHAT_MESSAGE = "chat:Message"
        private val log = LoggerFactory.getLogger("sidekick.inbox")
    }
}
