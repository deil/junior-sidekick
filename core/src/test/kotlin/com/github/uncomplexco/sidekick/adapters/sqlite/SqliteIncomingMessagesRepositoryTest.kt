package com.github.uncomplexco.sidekick.adapters.sqlite

import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.chat.BatchKey
import com.github.uncomplexco.sidekick.application.chat.ChatConversationId
import com.github.uncomplexco.sidekick.application.chat.ChatMessageEvent
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.IncomingChatFile
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageType
import com.github.uncomplexco.sidekick.application.chat.SteeringInbox
import com.github.uncomplexco.sidekick.application.chat.SteeringInput
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.testing.incomingMessageQueue
import java.nio.file.Path
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SqliteIncomingMessagesRepositoryTest {
    @TempDir lateinit var dir: Path
    private val configuration = SqliteConfiguration()
    private val config
        get() = AgentConfig("Sidekick", dir.toString(), dir.resolve("workspace").toString())

    private fun open() =
        configuration.sidekickDataSource(config).let {
            SqliteIncomingMessagesRepository(
                configuration.sidekickJdbcClient(it),
                configuration.sidekickTransactions(it),
            )
        }

    private val conversation = ChatConversationId("channel", "thread")
    private val key = BatchKey.Thread(conversation)
    private val root = BatchKey.Single(conversation.copy(threadId = null), "thread")
    private val message =
        IncomingMessage(
            "1",
            50,
            MessageAuthor("alice", "Alice"),
            "hello",
            IncomingMessageType.EXPLICIT_MENTION,
            listOf(
                IncomingChatFile("f", "file.txt", "text/plain", "txt", "download", "link", null)
            ),
        )

    @Test
    fun `reopening preserves complete messages in enqueue order until drained`() = runBlocking {
        val store = open()
        val earlier = message.copy(id = "2", createdAtMs = 10)
        store.append(key, message)
        store.append(key, earlier)

        assertEquals(listOf(message, earlier), open().drain(setOf(key)).map { it.message })
        assertTrue(open().drain(setOf(key)).isEmpty())
    }

    @Test
    fun `drain preserves other platforms and independent root batches`() = runBlocking {
        val store = open()
        val discord = BatchKey.Thread(conversation.copy(platform = ChatPlatform.DISCORD))
        listOf(key, discord, root).forEach { store.append(it, message) }

        store.drain(setOf(key))

        assertEquals(listOf(message), store.drain(setOf(discord)).map { it.message })
        assertEquals(listOf(message), store.drain(setOf(root)).map { it.message })
    }

    @Test
    fun `live input drains stored thread rows in SQLite order alongside root rows`() = runBlocking {
        withTimeout(5_000) {
            // Arrange
            val stored = message.copy(id = "old-thread", createdAtMs = 300, files = emptyList())
            val storedRoot = message.copy(id = "thread", createdAtMs = 200)
            val live = message.copy(id = "live-thread", createdAtMs = 100)
            configuration
                .sidekickJdbcClient(configuration.sidekickDataSource(config))
                .sql(
                    """
                    INSERT INTO pending_incoming_messages (platform, batch_key, queued_at, message_json)
                    VALUES ('SLACK', '["thread","CHANNEL","channel","thread"]', '2026-01-01T00:00:00Z', ?)
                    """
                        .trimIndent()
                )
                .param(
                    """{"id":"old-thread","createdAtMs":300,"sender":{"username":"alice","fullName":"Alice"},"text":"hello","type":"EXPLICIT_MENTION"}"""
                )
                .update()
            val store = open()
            val job = SupervisorJob()
            val active = CompletableDeferred<SteeringInbox>()
            val finish = CompletableDeferred<Unit>()
            val queue =
                incomingMessageQueue(
                    SidekickCoroutineScope(CoroutineScope(job)),
                    store,
                ) { _, _, inbox ->
                    check(active.complete(inbox)) { "A second batch was dispatched" }
                    finish.await()
                }
            val id = ConversationId("channel", "thread")
            val rootEvent = ChatMessageEvent("channel", null, storedRoot)
            val liveEvent = ChatMessageEvent("channel", "thread", live)

            try {
                queue.enqueue(root.conversationId, id, storedRoot, ChatPlatform.SLACK)
                val inbox = active.await()

                // Act
                queue.enqueue(root.conversationId, id, storedRoot, ChatPlatform.SLACK)
                queue.enqueue(conversation, id, live, ChatPlatform.SLACK)
                val drained = assertIs<SteeringInput.Messages>(inbox.drain())
                finish.complete(Unit)
                job.children.toList().forEach { it.join() }

                // Assert
                assertEquals(
                    listOf(ChatMessageEvent("channel", "thread", stored), rootEvent, liveEvent),
                    drained.events,
                )
                assertTrue(open().drain(setOf(key, root)).isEmpty())
            } finally {
                job.cancelAndJoin()
            }
        }
    }

    @Test
    fun `append records UTC enqueue time independently of message creation time`() = runBlocking {
        val store = open()
        val before = Instant.now()
        store.append(key, message)
        val after = Instant.now()

        val jdbc = configuration.sidekickJdbcClient(configuration.sidekickDataSource(config))
        val queuedAt =
            jdbc
                .sql("SELECT queued_at FROM pending_incoming_messages")
                .query(String::class.java)
                .single()
        assertTrue(Instant.parse(queuedAt) in before..after)
    }
}
