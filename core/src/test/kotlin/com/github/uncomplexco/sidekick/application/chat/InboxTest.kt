package com.github.uncomplexco.sidekick.application.chat

import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.core.Project
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.ports.InboxItem
import com.github.uncomplexco.sidekick.testing.InMemoryInboxRepository
import com.github.uncomplexco.sidekick.testing.InMemoryProjectsRepository
import com.github.uncomplexco.sidekick.testing.InMemorySessionsRepository
import com.github.uncomplexco.sidekick.testing.StubChatAdapter
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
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
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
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
        val initiallyEmpty = first.inbox.drain()
        val accepted = listOf(enqueue(newer), enqueue(older))
        inbox.wake(SESSION)

        val steered = first.inbox.drain()
        val empty = first.inbox.drain()
        val finalAccepted = enqueue(final)

        assertEquals(listOf(root), first.events)
        assertEquals(SteeringInput.Messages(emptyList()), initiallyEmpty)
        assertEquals(listOf(true, true), accepted)
        assertEquals(SteeringInput.Messages(listOf(newer, older)), steered)
        assertEquals(SteeringInput.Messages(emptyList()), empty)
        assertTrue(finalAccepted)
        assertTrue(turns.tryReceive().isFailure)
        first.finish.complete(Unit)
        val second = turns.receive()
        assertEquals(listOf(final), second.events)
        second.finish.complete(Unit)
        awaitConsumers()
        assertEquals(emptyList(), items.pending(SESSION))
    }

    @Test
    fun `expired steering cannot read stop or take input from a subsequent turn`() = inboxTest {
        enqueue(event("first"))
        val first = turns.receive()
        enqueue(event("second"))
        first.finish.complete(Unit)
        val second = turns.receive()
        val pending = event("pending")
        enqueue(pending)

        assertFailsWith<IllegalStateException> { first.inbox.stopRequested() }
        assertFailsWith<IllegalStateException> { first.inbox.drain() }
        assertEquals(SteeringInput.Messages(listOf(pending)), second.inbox.drain())
    }

    @Test
    fun `stop discards pending input and rejects input until the handler returns`() = inboxTest {
        enqueue(event("root", null))
        val first = turns.receive()
        enqueue(event("waiting"))

        inbox.requestStop(SESSION)
        val atCheckpoint = first.inbox.drain()
        val atNextCheckpoint = first.inbox.drain()
        val accepted = enqueue(event("during-stop"))

        assertTrue(first.inbox.stopRequested())
        assertEquals(SteeringInput.StopRequested, atCheckpoint)
        assertEquals(SteeringInput.StopRequested, atNextCheckpoint)
        assertFalse(accepted)
        assertEquals(emptyList(), items.pending(SESSION))
        first.finish.complete(Unit)
        awaitConsumers()
        assertTrue(turns.tryReceive().isFailure)
        val fresh = event("fresh")
        assertTrue(enqueue(fresh))
        val second = turns.receive()
        assertEquals(listOf(fresh), second.events)
        assertFalse(second.inbox.stopRequested())
    }

    @Test
    fun `stopping one session leaves its sibling running with its own pending inputs`() =
        inboxTest {
            enqueue(event("root", null))
            val first = turns.receive()
            enqueue(event("sibling", null), SIBLING)
            val sibling = turns.receive()
            val pending = event("pending", "sibling")
            enqueue(pending, SIBLING)

            inbox.requestStop(SESSION)

            assertTrue(first.inbox.stopRequested())
            assertFalse(sibling.inbox.stopRequested())
            assertEquals(SteeringInput.Messages(listOf(pending)), sibling.inbox.drain())
        }

    @Test
    fun `idle stop preserves persisted input without starting a consumer`() = inboxTest {
        val payload = Json.encodeToJsonElement(event("pending"))
        items.enqueue(SESSION, Inbox.CHAT_MESSAGE, payload)

        inbox.requestStop(SESSION)
        awaitConsumers()

        assertEquals(listOf(payload), items.pending(SESSION).map { it.payload })
        assertEquals(emptyList(), adapterLookups)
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
    fun `cancelling the consumer scope expires steering and leaves pending input in storage`() =
        inboxTest {
            assertTrue(enqueue(event("first")))
            val first = turns.receive()
            val pending = event("pending")
            assertTrue(enqueue(pending))

            cancelConsumers()

            assertFailsWith<IllegalStateException> { first.inbox.drain() }
            assertTrue(turns.tryReceive().isFailure)
            assertEquals(
                listOf(Json.encodeToJsonElement(pending)),
                items.pending(SESSION).map { it.payload },
            )
        }

    @Test
    fun `a failed handler expires steering and dispatches only unconsumed input`() = inboxTest {
        assertTrue(enqueue(event("first")))
        val first = turns.receive()
        val consumed = event("consumed")
        assertTrue(enqueue(consumed))
        assertEquals(SteeringInput.Messages(listOf(consumed)), first.inbox.drain())
        val pending = event("pending")
        assertTrue(enqueue(pending))

        first.finish.completeExceptionally(IllegalStateException("handler failed"))
        val second = turns.receive()
        second.finish.complete(Unit)
        awaitConsumers()

        assertFailsWith<IllegalStateException> { first.inbox.drain() }
        assertEquals(listOf(pending), second.events)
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
            val first = turns.receive()
            val pending = event("pending")
            assertTrue(enqueue(pending))
            inbox.wake(SIBLING)
            try {
                lookupStarted.await()

                val steered = first.inbox.drain()

                assertEquals(SteeringInput.Messages(listOf(pending)), steered)
            } finally {
                finishLookup.countDown()
            }
        }
    }

    @Test
    fun `waking a projectless session preserves its pending input`() = inboxTest {
        val payload = Json.encodeToJsonElement(event("pending"))
        items.enqueue(HEADLESS, Inbox.CHAT_MESSAGE, payload)

        inbox.wake(HEADLESS)
        awaitConsumers()

        assertEquals(listOf(payload), items.pending(HEADLESS).map { it.payload })
        assertEquals(emptyList(), adapterLookups)
        assertTrue(turns.tryReceive().isFailure)
    }

    @Test
    fun `unsupported event types are rejected before persistence or wake`() = inboxTest {
        val accepted = inbox.enqueue(SESSION, "other:Event", JsonNull)
        awaitConsumers()

        assertFalse(accepted)
        assertEquals(emptyList(), items.pending(SESSION))
        assertEquals(emptyList(), adapterLookups)
    }

    @Test
    fun `invalid chat payload fails before persistence or wake`() = inboxTest {
        assertFailsWith<SerializationException> {
            inbox.enqueue(SESSION, Inbox.CHAT_MESSAGE, JsonNull)
        }
        awaitConsumers()

        assertEquals(emptyList(), items.pending(SESSION))
        assertEquals(emptyList(), adapterLookups)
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
            assertEquals(listOf(fresh), turn.events)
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
                            consumed += assertIs<SteeringInput.Messages>(turn.inbox.drain()).events
                        }
                    }
                start.complete(Unit)
                producers.joinAll()
                steering.join()
            }
            consumed += assertIs<SteeringInput.Messages>(turn.inbox.drain()).events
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
        private val chat = StubChatAdapter()
        val adapterLookups = mutableListOf<ChatPlatform>()
        val items = InMemoryInboxRepository(sessions, afterDrain)
        val turns = Channel<RunningTurn>(Channel.UNLIMITED)
        val inbox =
            Inbox(
                SidekickCoroutineScope(scope),
                items,
                sessions,
                projects,
                findChat = { platform ->
                    adapterLookups += platform
                    chat
                },
            ) { _, events, _, inbox ->
                val turn = RunningTurn(events, inbox)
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
            inbox.enqueue(sessionUid, Inbox.CHAT_MESSAGE, Json.encodeToJsonElement(event))

        suspend fun awaitConsumers() = owner.children.toList().joinAll()

        suspend fun cancelConsumers() = owner.cancelAndJoin()
    }

    private data class RunningTurn(
        val events: List<ChatMessageEvent>,
        val inbox: SteeringInbox,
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
