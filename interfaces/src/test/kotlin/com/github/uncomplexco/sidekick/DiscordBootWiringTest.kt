package com.github.uncomplexco.sidekick

import com.github.uncomplexco.sidekick.adapters.discord.DiscordIngress
import com.github.uncomplexco.sidekick.adapters.discord.DiscordJdaTestGateway
import com.github.uncomplexco.sidekick.adapters.discord.DiscordSentMessage
import com.github.uncomplexco.sidekick.adapters.discord.toIncomingMessage
import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.agent.AgentResponse
import com.github.uncomplexco.sidekick.application.agent.AgentTurnExecutor
import com.github.uncomplexco.sidekick.application.agent.TurnExecutionResult
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.chat.DiscordBackedChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.conversation.ConversationStateStore
import com.github.uncomplexco.sidekick.application.core.Project
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.application.stats.AgentStats
import com.github.uncomplexco.sidekick.application.stats.AgentUsageStats
import com.github.uncomplexco.sidekick.ports.ProjectsRepository
import java.nio.file.Path
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.hooks.EventListener
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.ArgumentMatchers.isA
import org.mockito.Mockito.verify
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.bean.override.convention.TestBean

@SpringBootTest(
    classes = [DiscordBootTestApplication::class],
    properties = ["adapters.chat.platform=discord", "adapters.discord.bot.token=test"],
)
class DiscordBootWiringTest {
    @TestBean lateinit var gateway: JDA
    @TestBean lateinit var sidekickCoroutineScope: SidekickCoroutineScope
    @TestBean lateinit var agentTurnExecutor: AgentTurnExecutor
    @Autowired lateinit var agent: AgentConfig
    @Autowired lateinit var adapters: List<ChatPlatformAdapter>
    @Autowired private lateinit var ingress: DiscordIngress
    @Autowired lateinit var projects: ProjectsRepository
    @Autowired @Qualifier("sidekickJdbcClient") private lateinit var jdbc: JdbcClient
    @Autowired lateinit var store: ConversationStateStore

    @Test
    fun `Discord starts with one shared adapter and registers the gateway listener`() {
        val adapter = assertIs<DiscordBackedChatPlatformAdapter>(adapters.single())
        assertEquals("999", adapter.botUsername)
        assertEquals("999", agent.botUsername)
        verify(gateway).addEventListener(isA(EventListener::class.java))
    }

    @Test
    fun `Spring Inbox resolves the Discord project adapter and publishes its turn`() = runBlocking {
        val parent = discord.guildChannel("100")
        val thread = discord.thread("200")
        discord.registerStarterThread(thread, parent)
        discord.typing(thread)
        discord.recordReactions(parent)
        val sent = mutableListOf<String>()
        discord.send(thread) {
            sent += it
            DiscordSentMessage("201", 1_000)
        }
        val session = ConversationId("100", "200")

        ingress.receive(discord.guildMention("200", parent).toIncomingMessage())
        joinInbox()

        assertEquals("Spring reply", sent.single().lineSequence().first())
        assertEquals(listOf("200", "201"), store.load(session).messages.map { it.id })
        assertEquals(emptyList(), pendingInput(session.lockKey()))
    }

    @Test
    fun `Spring Inbox retains committed rows when the project adapter is missing`() = runBlocking {
        val parent = discord.guildChannel("101")
        val session = ConversationId("101", "202")
        projects.addIfAbsent(
            Project("101", ChatPlatform.SLACK, "Old project", "101", Instant.EPOCH)
        )

        ingress.receive(discord.guildMention("202", parent).toIncomingMessage())
        joinInbox()

        assertEquals(
            listOf(
                PendingInput(
                    assertNotNull(projects.findByUid("101")?.id),
                    "chat:Message",
                    "101",
                    null,
                    "202",
                )
            ),
            pendingInput(session.lockKey()),
        )
        assertFalse(store.exists(session))
    }

    private data class PendingInput(
        val projectId: Long,
        val type: String,
        val channel: String,
        val thread: String?,
        val messageId: String,
    )

    private fun pendingInput(sessionUid: String): List<PendingInput> =
        jdbc
            .sql(
                """
                SELECT sessions.project_id, inbox_items.type,
                       json_extract(payload_json, '$.channelId') AS channel,
                       json_extract(payload_json, '$.threadId') AS thread,
                       json_extract(payload_json, '$.message.id') AS message_id
                FROM inbox_items JOIN sessions ON sessions.id = inbox_items.session_id
                WHERE sessions.uid = :sessionUid
                ORDER BY inbox_items.id
                """
                    .trimIndent()
            )
            .param("sessionUid", sessionUid)
            .query { row, _ ->
                PendingInput(
                    row.getLong("project_id"),
                    row.getString("type"),
                    row.getString("channel"),
                    row.getString("thread"),
                    row.getString("message_id"),
                )
            }
            .list()

    private suspend fun joinInbox() {
        withTimeout(5_000) { inboxJob.children.toList().forEach { it.join() } }
    }

    companion object {
        @TempDir @JvmField var directory: Path? = null
        private val discord = DiscordJdaTestGateway()
        private val inboxJob = SupervisorJob()

        @JvmStatic fun gateway(): JDA = discord.jda

        @JvmStatic fun sidekickCoroutineScope() = SidekickCoroutineScope(CoroutineScope(inboxJob))

        @JvmStatic
        fun agentTurnExecutor() = AgentTurnExecutor { _, _, _, _ ->
            TurnExecutionResult.Completed(
                AgentResponse("Spring reply"),
                AgentStats("normal", AgentUsageStats()),
            )
        }

        @JvmStatic
        @DynamicPropertySource
        fun workspace(properties: DynamicPropertyRegistry) {
            val root = requireNotNull(directory)
            properties.add("agent.state-directory") { root.resolve("state").toString() }
            properties.add("agent.working-directory") { root.resolve("workspace").toString() }
        }
    }
}

@SpringBootConfiguration
@EnableAutoConfiguration
@EnableSidekick
private class DiscordBootTestApplication {
    @Bean fun hostCoroutineScope(): CoroutineScope = CoroutineScope(SupervisorJob())
}
