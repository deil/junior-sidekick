package com.github.uncomplexco.sidekick.adapters.sqlite

import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.chat.ChatMessageEvent
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.chat.Inbox
import com.github.uncomplexco.sidekick.application.chat.IncomingChatFile
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageType
import com.github.uncomplexco.sidekick.application.chat.SteeringInbox
import com.github.uncomplexco.sidekick.application.chat.SteeringInput
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.core.Project
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.testing.StubChatAdapter
import java.nio.file.Path
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.jdbc.core.simple.JdbcClient

class SqliteInboxExecutionTest {
    @TempDir lateinit var dir: Path

    private val configuration = SqliteConfiguration()
    private val config
        get() = AgentConfig("Sidekick", dir.resolve("state").toString(), dir.toString())

    private val source by lazy { configuration.sidekickDataSource(config) }
    private val jdbc by lazy { configuration.sidekickJdbcClient(source) }
    private val projects by lazy { SqliteProjectsRepository(jdbc) }
    private val sessions by lazy { SqliteSessionsRepository(jdbc) }
    private val repository by lazy {
        SqliteInboxRepository(jdbc, configuration.sidekickTransactions(source))
    }
    private val conversation = ConversationId("D123", "root")
    private val session by lazy {
        val project = Project("project", ChatPlatform.SLACK, "Project", "D123", Instant.EPOCH)
        projects.addIfAbsent(project)
        sessions.insert(
            conversation.lockKey(),
            checkNotNull(projects.findByUid(project.uid)?.id),
            Instant.EPOCH,
        )
    }

    @Test
    fun `pending root and reply survive a missing adapter and are handled on explicit wake`() =
        runBlocking {
            withTimeout(10_000) {
                val sessionUid = session.uid
                val root = event("root", null, 200)
                val reply =
                    event(
                        "reply",
                        "root",
                        100,
                        listOf(
                            IncomingChatFile(
                                "F123",
                                "file.txt",
                                "text/plain",
                                "txt",
                                "download",
                                "link",
                                null,
                            )
                        ),
                    )
                val owner = SupervisorJob(coroutineContext[Job])
                val scope = SidekickCoroutineScope(CoroutineScope(coroutineContext + owner))
                val handled =
                    mutableListOf<
                        Triple<ConversationId, List<ChatMessageEvent>, ChatPlatformAdapter>
                    >()
                val slack: ChatPlatformAdapter = StubChatAdapter()
                val discord = StubChatAdapter(platform = ChatPlatform.DISCORD)
                var adapters: Map<ChatPlatform, ChatPlatformAdapter> =
                    mapOf(ChatPlatform.DISCORD to discord)
                fun newInbox(repository: SqliteInboxRepository) =
                    Inbox(scope, repository, sessions, projects, { adapters[it] }) {
                        id,
                        events,
                        chat,
                        _ ->
                        handled += Triple(id, events, chat)
                    }
                val inbox = newInbox(repository)
                try {
                    val rootAccepted =
                        inbox.enqueue(
                            sessionUid,
                            Inbox.CHAT_MESSAGE,
                            Json.encodeToJsonElement(root),
                        )
                    owner.children.toList().joinAll()
                    val replyAccepted =
                        inbox.enqueue(
                            sessionUid,
                            Inbox.CHAT_MESSAGE,
                            Json.encodeToJsonElement(reply),
                        )
                    owner.children.toList().joinAll()
                    assertTrue(rootAccepted)
                    assertTrue(replyAccepted)
                    assertEquals(emptyList(), handled)
                    assertEquals(2, pending(jdbc, session.id))
                    inbox.requestStop(sessionUid)
                    adapters = mapOf(ChatPlatform.DISCORD to discord, ChatPlatform.SLACK to slack)

                    val reopenedSource = configuration.sidekickDataSource(config)
                    val reopenedJdbc = configuration.sidekickJdbcClient(reopenedSource)
                    val reopened =
                        newInbox(
                            SqliteInboxRepository(
                                reopenedJdbc,
                                configuration.sidekickTransactions(reopenedSource),
                            )
                        )
                    assertEquals(emptyList(), owner.children.toList())
                    assertEquals(2, pending(jdbc, session.id))
                    reopened.wake(sessionUid)
                    owner.children.toList().joinAll()

                    assertEquals(
                        listOf(Triple(conversation, listOf(root, reply), slack)),
                        handled,
                    )
                    assertEquals(0, pending(reopenedJdbc, session.id))
                    assertEquals(session, sessions.findByUid(sessionUid))
                } finally {
                    owner.cancelAndJoin()
                }
            }
        }

    @Test
    fun `steering drains stored and live replies in SQLite insertion order`() = runBlocking {
        withTimeout(10_000) {
            val sessionUid = session.uid
            val root = event("root", null, 100)
            val stored = event("stored", "root", 300)
            val live = event("live", "root", 200)
            val active = CompletableDeferred<SteeringInbox>()
            val finish = CompletableDeferred<Unit>()
            val batches = mutableListOf<List<ChatMessageEvent>>()
            val chat = StubChatAdapter()
            val inbox =
                Inbox(
                    SidekickCoroutineScope(this),
                    repository,
                    sessions,
                    projects,
                    findChat = mapOf(ChatPlatform.SLACK to chat)::get,
                ) { _, events, _, steering ->
                    batches += events
                    active.complete(steering)
                    finish.await()
                }
            assertTrue(
                inbox.enqueue(sessionUid, Inbox.CHAT_MESSAGE, Json.encodeToJsonElement(root))
            )
            val steering = active.await()
            repository.enqueue(sessionUid, Inbox.CHAT_MESSAGE, Json.encodeToJsonElement(stored))
            assertTrue(
                inbox.enqueue(sessionUid, Inbox.CHAT_MESSAGE, Json.encodeToJsonElement(live))
            )
            assertEquals(2, pending(jdbc, session.id))

            val drained = steering.drain()
            finish.complete(Unit)
            coroutineContext.job.children.toList().joinAll()

            assertEquals(SteeringInput.Messages(listOf(stored, live)), drained)
            assertEquals(listOf(listOf(root)), batches)
            assertEquals(0, pending(jdbc, session.id))
        }
    }

    private fun pending(jdbc: JdbcClient, sessionId: Long): Int =
        jdbc
            .sql("SELECT count(*) FROM inbox_items WHERE session_id = ?")
            .param(sessionId)
            .query(Int::class.java)
            .single()

    private fun event(
        id: String,
        threadId: String?,
        createdAtMs: Long,
        files: List<IncomingChatFile> = emptyList(),
    ) =
        ChatMessageEvent(
            "D123",
            threadId,
            IncomingMessage(
                id,
                createdAtMs,
                MessageAuthor("U123", "Alice"),
                id,
                IncomingMessageType.ASSISTANT_MESSAGE,
                files,
            ),
        )
}
