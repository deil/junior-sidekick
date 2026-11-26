package com.github.uncomplexco.sidekick.adapters.sqlite

import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.chat.BatchKey
import com.github.uncomplexco.sidekick.application.chat.ChatConversationId
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.IncomingChatFile
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageType
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import java.nio.file.Path
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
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

        assertEquals(listOf(message, earlier), open().drain(key))
        assertTrue(open().drain(key).isEmpty())
    }

    @Test
    fun `drain preserves other platforms and independent root batches`() = runBlocking {
        val store = open()
        val discord = BatchKey.Thread(conversation.copy(platform = ChatPlatform.DISCORD))
        val root = BatchKey.Single(conversation.copy(threadId = null), "thread")
        listOf(key, discord, root).forEach { store.append(it, message) }

        store.drain(key)

        assertEquals(listOf(message), store.drain(discord))
        assertEquals(listOf(message), store.drain(root))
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
