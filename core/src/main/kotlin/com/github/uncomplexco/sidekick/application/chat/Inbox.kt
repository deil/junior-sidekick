package com.github.uncomplexco.sidekick.application.chat

import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.ports.InboxItem
import com.github.uncomplexco.sidekick.ports.InboxRepository
import com.github.uncomplexco.sidekick.ports.ProjectsRepository
import com.github.uncomplexco.sidekick.ports.SessionsRepository
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import org.slf4j.LoggerFactory

class Inbox(
    private val scope: SidekickCoroutineScope,
    private val items: InboxRepository,
    private val sessions: SessionsRepository,
    private val projects: ProjectsRepository,
    private val chatAdapters: ChatPlatformAdapterFactory,
    private val handleBatch:
        suspend (
            ConversationId,
            List<InboxItem>,
            ChatPlatformAdapter,
            Inbox,
        ) -> Unit,
) {
    // Serialize storage operations and ownership changes; never hold the lock across a turn.
    private val mutex = Mutex()
    private val consumers = ConcurrentHashMap<String, Consumer>()

    /** Returns false while the session's current turn is stopping. */
    suspend fun enqueue(sessionUid: String, type: String, payload: JsonElement): Boolean =
        mutex.withLock {
            if (stopRequested(sessionUid)) return@withLock false

            items.enqueue(sessionUid, type, payload)
            log.info("{} enqueued {}", sessionUid, type)
            wakeLocked(sessionUid)
            true
        }

    suspend fun wake(sessionUid: String) {
        mutex.withLock { wakeLocked(sessionUid) }
    }

    fun stopRequested(sessionUid: String): Boolean = consumers[sessionUid]?.state == State.STOPPING

    /** Takes new input for the active handler. Stop takes priority under the same lock. */
    suspend fun drain(sessionUid: String): List<InboxItem> = mutex.withLock {
        if (consumers[sessionUid]?.state != State.ACTIVE) return@withLock emptyList()
        drainPending(sessionUid)
    }

    suspend fun requestStop(sessionUid: String) {
        mutex.withLock {
            val consumer = consumers[sessionUid] ?: return
            val active = consumer.state != State.WAITING
            if (active) consumer.state = State.STOPPING
            val discarded = items.drain(sessionUid)
            if (active || discarded.isNotEmpty()) {
                log.info(
                    "{} stop requested; discarded {} pending items",
                    sessionUid,
                    discarded.size,
                )
            }
        }
    }

    private fun wakeLocked(sessionUid: String) {
        if (consumers.containsKey(sessionUid)) return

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
            val chat = platform?.let(chatAdapters::find)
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
                val batch = mutex.withLock {
                    val pending = drainPending(sessionUid)
                    if (pending.isEmpty()) {
                        consumers.remove(sessionUid)
                        return
                    }
                    consumer.state = State.ACTIVE
                    pending
                }

                runBatch(conversationId, batch, chat, consumer)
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
        batch: List<InboxItem>,
        chat: ChatPlatformAdapter,
        consumer: Consumer,
    ) {
        try {
            currentCoroutineContext().ensureActive()
            log.info("{} dispatching {} inbox items", conversationId.lockKey(), batch.size)
            handleBatch(conversationId, batch, chat, this)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            log.error("{} failed to process batch", conversationId.lockKey(), error)
        } finally {
            withContext(NonCancellable) {
                mutex.withLock { consumer.state = State.WAITING }
            }
        }
    }

    private suspend fun drainPending(sessionUid: String): List<InboxItem> {
        currentCoroutineContext().ensureActive()
        return items.drain(sessionUid)
    }

    private class Consumer {
        @Volatile var state = State.WAITING
    }

    private enum class State {
        WAITING,
        ACTIVE,
        STOPPING,
    }

    companion object {
        private val log = LoggerFactory.getLogger("sidekick.inbox")
    }
}
