package com.github.uncomplexco.sidekick.application.chat

import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.core.Project
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.ports.InboxItem
import com.github.uncomplexco.sidekick.testing.InMemoryInboxRepository
import com.github.uncomplexco.sidekick.testing.InMemoryProjectsRepository
import com.github.uncomplexco.sidekick.testing.InMemorySessionsRepository
import com.github.uncomplexco.sidekick.testing.StubChatAdapter
import com.github.uncomplexco.sidekick.testing.chatEvent
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import org.junit.jupiter.api.Test

private const val SESSION = "C123:root"
private const val SIBLING = "C123:sibling"
private const val HEADLESS = "headless"

class InboxTest {
    @Test
    fun `steering drains in enqueue order and later input starts the next turn`() = inboxTest {
        val root = event("root", null)
        val older = event("older", "root", createdAtMs = 100)
        val newer = event("newer", "root", createdAtMs = 200)
        val final = event("final", "root")
        enqueue(root)
        val first = turns.receive()
        val initiallyEmpty = inbox.drain(SESSION)
        val accepted = listOf(enqueue(newer), enqueue(older))
        inbox.wake(SESSION)

        val steered = inbox.drain(SESSION).map(InboxItem::chatEvent)
        val empty = inbox.drain(SESSION)
        val finalAccepted = enqueue(final)

        assertEquals(listOf(root), first.items.map(InboxItem::chatEvent))
        assertEquals(emptyList(), initiallyEmpty)
        assertEquals(listOf(true, true), accepted)
        assertEquals(listOf(newer, older), steered)
        assertEquals(emptyList(), empty)
        assertTrue(finalAccepted)
        assertTrue(turns.tryReceive().isFailure)
        first.finish.complete(Unit)
        val second = turns.receive()
        assertEquals(listOf(final), second.items.map(InboxItem::chatEvent))
        second.finish.complete(Unit)
        awaitConsumers()
        assertEquals(emptyList(), items.pending(SESSION))
    }

    @Test
    fun `stop discards pending input and rejects input until the handler returns`() = inboxTest {
        enqueue(event("root", null))
        val first = turns.receive()
        assertTrue(inbox.enqueue(SESSION, "test:Pending", JsonNull))

        inbox.requestStop(SESSION)
        val atCheckpoint = inbox.stopRequested(SESSION)
        val drained = inbox.drain(SESSION)
        val atNextCheckpoint = inbox.stopRequested(SESSION)
        val accepted = inbox.enqueue(SESSION, "test:Pending", JsonPrimitive("during-stop"))

        assertTrue(atCheckpoint)
        assertEquals(emptyList(), drained)
        assertTrue(atNextCheckpoint)
        assertFalse(accepted)
        assertEquals(emptyList(), items.pending(SESSION))
        first.finish.complete(Unit)
        awaitConsumers()
        assertFalse(inbox.stopRequested(SESSION))
        assertTrue(turns.tryReceive().isFailure)
        val fresh = event("fresh")
        assertTrue(enqueue(fresh))
        val second = turns.receive()
        assertEquals(listOf(fresh), second.items.map(InboxItem::chatEvent))
        assertFalse(inbox.stopRequested(SESSION))
    }

    @Test
    fun `stopping one session leaves its sibling running with its own pending inputs`() =
        inboxTest {
            enqueue(event("root", null))
            turns.receive()
            enqueue(event("sibling", null), SIBLING)
            turns.receive()
            val pending = event("pending", "sibling")
            enqueue(pending, SIBLING)

            inbox.requestStop(SESSION)

            assertTrue(inbox.stopRequested(SESSION))
            assertFalse(inbox.stopRequested(SIBLING))
            assertEquals(listOf(pending), inbox.drain(SIBLING).map(InboxItem::chatEvent))
        }

    @Test
    fun `sessions on the same platform dispatch with the shared adapter`() = inboxTest {
        val root = event("root", null)
        val sibling = event("sibling", null)

        val rootAccepted = enqueue(root)
        val first = turns.receive()
        val siblingAccepted = enqueue(sibling, SIBLING)
        val second = turns.receive()
        first.finish.complete(Unit)
        second.finish.complete(Unit)
        awaitConsumers()

        assertTrue(rootAccepted)
        assertTrue(siblingAccepted)
        assertSame(chat, first.chat)
        assertSame(chat, second.chat)
    }

    @Test
    fun `idle stop preserves persisted input without starting a consumer`() = inboxTest {
        val payload = Json.encodeToJsonElement(event("pending"))
        items.enqueue(SESSION, "chat:Message", payload)

        inbox.requestStop(SESSION)
        awaitConsumers()

        assertEquals(listOf(payload), items.pending(SESSION).map { it.payload })
        assertFalse(inbox.stopRequested(SESSION))
        assertTrue(turns.tryReceive().isFailure)
    }

    @Test
    fun `stop discards the seed of a registered consumer before dispatch`() = inboxTest {
        val seed = event("seed")
        assertTrue(enqueue(seed))

        inbox.requestStop(SESSION)
        awaitConsumers()

        assertEquals(emptyList(), items.pending(SESSION))
        assertTrue(turns.tryReceive().isFailure)
        assertFalse(inbox.stopRequested(SESSION))
    }

    @Test
    fun `a handler that returns cancelled leaves the next batch in storage`() =
        inboxTest(afterTurn = { currentCoroutineContext().cancel() }) {
            assertTrue(enqueue(event("first")))
            val first = turns.receive()
            val pending = event("pending")
            assertTrue(enqueue(pending))

            first.finish.complete(Unit)
            awaitConsumers()

            assertEquals(
                listOf(Json.encodeToJsonElement(pending)),
                items.pending(SESSION).map { it.payload },
            )
            assertTrue(turns.tryReceive().isFailure)
        }

    @Test
    fun `cancelling the consumer scope leaves pending input in storage`() = inboxTest {
        assertTrue(enqueue(event("first")))
        turns.receive()
        val pending = event("pending")
        assertTrue(enqueue(pending))

        cancelConsumers()

        assertEquals(emptyList(), inbox.drain(SESSION))
        assertTrue(turns.tryReceive().isFailure)
        assertEquals(
            listOf(Json.encodeToJsonElement(pending)),
            items.pending(SESSION).map { it.payload },
        )
    }

    @Test
    fun `a failed handler dispatches only unconsumed input`() = inboxTest {
        assertTrue(enqueue(event("first")))
        val first = turns.receive()
        val consumed = event("consumed")
        assertTrue(enqueue(consumed))
        assertEquals(listOf(consumed), inbox.drain(SESSION).map(InboxItem::chatEvent))
        val pending = event("pending")
        assertTrue(enqueue(pending))

        first.finish.completeExceptionally(IllegalStateException("handler failed"))
        val second = turns.receive()
        second.finish.complete(Unit)
        awaitConsumers()

        assertEquals(listOf(pending), second.items.map(InboxItem::chatEvent))
        assertTrue(turns.tryReceive().isFailure)
        assertEquals(emptyList(), items.pending(SESSION))
    }

    @Test
    fun `a blocked session lookup leaves steering for another session available`() {
        val lookupStarted = CompletableDeferred<Unit>()
        val finishLookup = CountDownLatch(1)
        val blockSiblingLookup =
            mapOf(
                SIBLING to
                    {
                        lookupStarted.complete(Unit)
                        check(finishLookup.await(10, TimeUnit.SECONDS)) {
                            "Session lookup was not released"
                        }
                    }
            )
        inboxTest(beforeFindSession = { blockSiblingLookup[it]?.invoke() }) {
            assertTrue(enqueue(event("first")))
            turns.receive()
            val pending = event("pending")
            assertTrue(enqueue(pending))
            inbox.wake(SIBLING)
            try {
                lookupStarted.await()

                val steered = inbox.drain(SESSION).map(InboxItem::chatEvent)

                assertEquals(listOf(pending), steered)
            } finally {
                finishLookup.countDown()
            }
        }
    }

    @Test
    fun `waking a projectless session preserves its pending input`() = inboxTest {
        val payload = Json.encodeToJsonElement(event("pending"))
        items.enqueue(HEADLESS, "chat:Message", payload)

        inbox.wake(HEADLESS)
        awaitConsumers()

        assertEquals(listOf(payload), items.pending(HEADLESS).map { it.payload })
        assertTrue(turns.tryReceive().isFailure)
    }

    @Test
    fun `typed JSON reaches both the initial batch and steering without conversion`() = inboxTest {
        assertTrue(inbox.enqueue(SESSION, "test:Initial", JsonNull))
        val turn = turns.receive()
        val payload = JsonPrimitive("steering input")

        val accepted = inbox.enqueue(SESSION, "test:Steering", payload)
        val steered = inbox.drain(SESSION)
        turn.finish.complete(Unit)
        awaitConsumers()

        assertEquals("test:Initial" to JsonNull, turn.items.single().let { it.type to it.payload })
        assertTrue(accepted)
        assertEquals("test:Steering" to payload, steered.single().let { it.type to it.payload })
        assertEquals(emptyList(), items.pending(SESSION))
        assertTrue(turns.tryReceive().isFailure)
    }

    @Test
    fun `enqueue racing an empty drain starts a consumer after ownership is released`() {
        val emptyDrain = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        inboxTest(
            afterDrain = {
                emptyDrain.complete(Unit)
                release.await()
            }
        ) {
            inbox.wake(SESSION)
            emptyDrain.await()
            val fresh = event("fresh")

            val acceptance = async(start = CoroutineStart.UNDISPATCHED) { enqueue(fresh) }
            release.complete(Unit)

            assertTrue(acceptance.await())
            val turn = turns.receive()
            assertEquals(listOf(fresh), turn.items.map(InboxItem::chatEvent))
            turn.finish.complete(Unit)
            awaitConsumers()
            assertTrue(turns.tryReceive().isFailure)
            assertEquals(emptyList(), items.pending(SESSION))
        }
    }

    @Test
    fun `steering during concurrent enqueues consumes every input once in each producer's order`() =
        inboxTest {
            assertTrue(enqueue(event("first")))
            val turn = turns.receive()
            val expected = (1..4).map { producer -> (1..20).map { event("$producer-$it") } }
            val start = CompletableDeferred<Unit>()
            val consumed = mutableListOf<ChatMessageEvent>()

            coroutineScope {
                val producers = expected.map { events ->
                    launch(Dispatchers.Default) {
                        start.await()
                        events.forEach { assertTrue(enqueue(it)) }
                    }
                }
                val steering =
                    launch(Dispatchers.Default) {
                        start.await()
                        repeat(20) {
                            consumed += inbox.drain(SESSION).map(InboxItem::chatEvent)
                        }
                    }
                start.complete(Unit)
                producers.joinAll()
                steering.join()
            }
            consumed += inbox.drain(SESSION).map(InboxItem::chatEvent)
            turn.finish.complete(Unit)
            awaitConsumers()

            assertEquals(
                expected.flatten().sortedBy { it.message.id },
                consumed.sortedBy { it.message.id },
            )
            assertEquals(
                expected,
                consumed
                    .groupBy { it.message.id.substringBefore('-') }
                    .toSortedMap()
                    .values
                    .toList(),
            )
            assertTrue(turns.tryReceive().isFailure)
            assertEquals(emptyList(), items.pending(SESSION))
        }

    private fun inboxTest(
        afterDrain: suspend (List<InboxItem>) -> Unit = {},
        afterTurn: suspend () -> Unit = {},
        beforeFindSession: (String) -> Unit = {},
        test: suspend Fixture.() -> Unit,
    ) = runBlocking {
        withTimeout(5_000) {
            val owner = SupervisorJob(coroutineContext[Job])
            val fixture =
                Fixture(
                    CoroutineScope(coroutineContext + owner),
                    owner,
                    afterDrain,
                    afterTurn,
                    beforeFindSession,
                )
            try {
                fixture.test()
            } finally {
                owner.cancelAndJoin()
            }
        }
    }

    private class Fixture(
        scope: CoroutineScope,
        private val owner: Job,
        afterDrain: suspend (List<InboxItem>) -> Unit,
        afterTurn: suspend () -> Unit,
        beforeFindSession: (String) -> Unit,
    ) : CoroutineScope by scope {
        private val sessions = InMemorySessionsRepository(beforeFindSession)
        private val projects = InMemoryProjectsRepository()
        val chat = StubChatAdapter()
        val items = InMemoryInboxRepository(sessions, afterDrain)
        val turns = Channel<RunningTurn>(Channel.UNLIMITED)
        val inbox =
            Inbox(
                SidekickCoroutineScope(scope),
                items,
                sessions,
                projects,
                chatAdapters = ChatPlatformAdapterFactory(listOf(chat)),
            ) { _, items, chat, _ ->
                val turn = RunningTurn(items, chat)
                turns.send(turn)
                turn.finish.await()
                afterTurn()
            }

        init {
            projects.addIfAbsent(
                Project("project", ChatPlatform.SLACK, "Project", "C123", Instant.EPOCH)
            )
            val projectId = checkNotNull(projects.findByUid("project")?.id)
            sessions.insert(SESSION, projectId, Instant.EPOCH)
            sessions.insert(SIBLING, projectId, Instant.EPOCH)
            sessions.insert(HEADLESS, null, Instant.EPOCH)
        }

        suspend fun enqueue(event: ChatMessageEvent, sessionUid: String = SESSION): Boolean =
            inbox.enqueue(sessionUid, "chat:Message", Json.encodeToJsonElement(event))

        suspend fun awaitConsumers() = owner.children.toList().joinAll()

        suspend fun cancelConsumers() = owner.cancelAndJoin()
    }

    private data class RunningTurn(
        val items: List<InboxItem>,
        val chat: ChatPlatformAdapter,
        val finish: CompletableDeferred<Unit> = CompletableDeferred(),
    )

    private fun event(id: String, threadId: String? = "root", createdAtMs: Long = 123) =
        ChatMessageEvent(
            "C123",
            threadId,
            IncomingMessage(
                id,
                createdAtMs,
                MessageAuthor("U123", "Alice"),
                id,
                IncomingMessageType.EXPLICIT_MENTION,
            ),
        )
}
