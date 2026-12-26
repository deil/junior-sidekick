package com.github.uncomplexco.sidekick.adapters.sqlite

import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.chat.ChatMessageEvent
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.chat.Inbox
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageType
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.core.Project
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.testing.StubChatAdapter
import java.nio.file.Path
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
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

    @Test
    fun `pending root and reply survive a missing adapter and are handled on explicit wake`() =
        runBlocking {
            withTimeout(10_000) {
                val configuration = SqliteConfiguration()
                val config =
                    AgentConfig("Sidekick", dir.resolve("state").toString(), dir.toString())
                val source = configuration.sidekickDataSource(config)
                val jdbc = configuration.sidekickJdbcClient(source)
                val projects = SqliteProjectsRepository(jdbc)
                val sessions = SqliteSessionsRepository(jdbc)
                val repository =
                    SqliteInboxRepository(jdbc, configuration.sidekickTransactions(source))
                val conversation = ConversationId("D123", "root")
                val sessionUid = conversation.lockKey()
                val project =
                    Project("project", ChatPlatform.SLACK, "Project", "D123", Instant.EPOCH)
                projects.addIfAbsent(project)
                val session =
                    sessions.insert(
                        sessionUid,
                        checkNotNull(projects.findByUid(project.uid)?.id),
                        Instant.EPOCH,
                    )
                val root = event("root", null)
                val reply = event("reply", "root")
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
                fun newInbox() =
                    Inbox(scope, repository, sessions, projects, { adapters[it] }) {
                        id,
                        events,
                        chat,
                        _ ->
                        handled += Triple(id, events, chat)
                    }
                val inbox = newInbox()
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

                    val reopened = newInbox()
                    assertEquals(emptyList(), owner.children.toList())
                    assertEquals(2, pending(jdbc, session.id))
                    reopened.wake(sessionUid)
                    owner.children.toList().joinAll()

                    assertEquals(
                        listOf(Triple(conversation, listOf(root, reply), slack)),
                        handled,
                    )
                    assertEquals(0, pending(jdbc, session.id))
                    assertEquals(session, sessions.findByUid(sessionUid))
                } finally {
                    owner.cancelAndJoin()
                }
            }
        }

    private fun pending(jdbc: JdbcClient, sessionId: Long): Int =
        jdbc
            .sql("SELECT count(*) FROM inbox_items WHERE session_id = ?")
            .param(sessionId)
            .query(Int::class.java)
            .single()

    private fun event(id: String, threadId: String?) =
        ChatMessageEvent(
            "D123",
            threadId,
            IncomingMessage(
                id,
                123,
                MessageAuthor("U123", "Alice"),
                id,
                IncomingMessageType.ASSISTANT_MESSAGE,
            ),
        )
}
