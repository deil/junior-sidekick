package com.github.uncomplexco.sidekick.testing

import ai.koog.agents.core.tools.Tool
import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.serialization.JSONObject
import ai.koog.serialization.typeToken
import com.github.uncomplexco.sidekick.adapters.files.FilesystemConversationStateStore
import com.github.uncomplexco.sidekick.adapters.files.LocalWorkspaceFilesystem
import com.github.uncomplexco.sidekick.adapters.git.WorkspaceGitFactory
import com.github.uncomplexco.sidekick.adapters.jgit.LocalGitCredentials
import com.github.uncomplexco.sidekick.adapters.jgit.LocalWorkspaceGit
import com.github.uncomplexco.sidekick.adapters.spring.SandboxExecutorConfig
import com.github.uncomplexco.sidekick.adapters.spring.SandboxExecutorFactory
import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.agent.AgentResponse
import com.github.uncomplexco.sidekick.application.agent.AgentRunResult
import com.github.uncomplexco.sidekick.application.agent.koog.RunId
import com.github.uncomplexco.sidekick.application.agent.tools.ToolExecutionContext
import com.github.uncomplexco.sidekick.application.agent.tools.ToolRegistration
import com.github.uncomplexco.sidekick.application.agent.workspace.VirtualPaths
import com.github.uncomplexco.sidekick.application.chat.ChatMessageEvent
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.chat.ChatSourceScope
import com.github.uncomplexco.sidekick.application.chat.DiscordBackedChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.chat.DiscordChannelHistoryMessage
import com.github.uncomplexco.sidekick.application.chat.DiscordChannelHistoryPage
import com.github.uncomplexco.sidekick.application.chat.DiscordThreadHistoryPage
import com.github.uncomplexco.sidekick.application.chat.IncomingChatFile
import com.github.uncomplexco.sidekick.application.chat.OutputChannel
import com.github.uncomplexco.sidekick.application.chat.PublishedMessage
import com.github.uncomplexco.sidekick.application.chat.SlackApiClient
import com.github.uncomplexco.sidekick.application.chat.SlackBackedChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.chat.SlackUserInfoResponse
import com.github.uncomplexco.sidekick.application.chat.TurnLifecycle
import com.github.uncomplexco.sidekick.application.conversation.AiModelProfile
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.runtime.SharedContext
import com.github.uncomplexco.sidekick.application.stats.AgentUsageStats
import com.github.uncomplexco.sidekick.application.stats.WeeklyStatsService
import com.github.uncomplexco.sidekick.application.tools.DefaultToolCatalogFactory
import com.github.uncomplexco.sidekick.application.tools.bash.BashToolConfig
import com.github.uncomplexco.sidekick.application.tools.mcp.ConnectedMcpServer
import com.github.uncomplexco.sidekick.application.tools.mcp.McpAuthTools
import com.github.uncomplexco.sidekick.application.tools.mcp.McpOAuthService
import com.github.uncomplexco.sidekick.application.tools.mcp.McpServersRegistry
import com.github.uncomplexco.sidekick.application.tools.mcp.McpToolsConfig
import com.github.uncomplexco.sidekick.application.tools.subagents.Subagent
import com.github.uncomplexco.sidekick.application.tools.subagents.SubagentCatalog
import com.github.uncomplexco.sidekick.application.tools.subagents.SubagentRunner
import com.github.uncomplexco.sidekick.application.turn.ConversationContext
import com.github.uncomplexco.sidekick.application.turn.ConversationHistory
import com.github.uncomplexco.sidekick.application.turn.ReplyAttachmentCollector
import com.github.uncomplexco.sidekick.application.turn.ResponseDelivery
import com.github.uncomplexco.sidekick.application.turn.ResponseMetadata
import com.github.uncomplexco.sidekick.application.turn.TurnContext
import com.github.uncomplexco.sidekick.ports.filesystem.WorkspaceFilesystemFactory
import com.github.uncomplexco.sidekick.tools.SidekickToolProvider
import com.slack.api.Slack
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.json.JsonObject

/** Shared real dependencies and test doubles for catalog and delegated execution tests. */
class ToolCatalogFixture(
    private val root: Path,
    bashEnabled: Boolean = true,
    providers: List<SidekickToolProvider> = emptyList(),
    mcp: McpToolsConfig = McpToolsConfig(),
    mcpServersRegistry: McpServersRegistry = CatalogMcpRegistry(),
) {
    val runner = CatalogSubagentRunner()
    val config = AgentConfig("Test", root.resolve("state").toString(), root.toString())
    val taskPersistence = TaskPersistenceFixture(config)
    private val store = FilesystemConversationStateStore(config, ChatPlatform.SLACK)
    val catalogs =
        DefaultToolCatalogFactory(
            SharedContext().apply { slackClient = Slack.getInstance().methods("unused") },
            config,
            StubSkillsCatalog(),
            mcp,
            McpAuthTools(mcp, McpOAuthService(config, mcp)),
            BashToolConfig().apply { enabled = bashEnabled },
            WorkspaceGitFactory { LocalWorkspaceGit(LocalGitCredentials(), it) },
            SandboxExecutorFactory(
                SandboxExecutorConfig().apply {
                    http.baseUrl = "http://localhost:1"
                    http.token = "unused"
                }
            ),
            WorkspaceFilesystemFactory(::LocalWorkspaceFilesystem),
            store,
            AutomationFixture(config).service,
            WeeklyStatsService(store),
            runner,
            { SubagentCatalog(listOf(Subagent("general", "General-purpose subagent", "Prompt"))) },
            providers,
            InMemoryProjectsRepository(),
            taskPersistence.taskRecorder,
            mcpServersRegistry,
        )

    fun execution(
        id: String = "parent",
        chat: CatalogChat = CatalogSlackChat(),
        headless: Boolean = false,
        conversationId: ConversationId = ConversationId("C123", "1.23"),
        chatChannelId: String = conversationId.channelId,
        chatSource: ChatSourceScope? = ChatSourceScope(chatChannelId),
    ): ToolExecutionContext {
        val paths =
            VirtualPaths(
                directory("$id/session"),
                directory("skills"),
                directory("global"),
                directory("$id/work"),
                directory("project"),
            )
        val turn =
            TurnContext(
                ConversationContext(
                    conversationId,
                    paths,
                    ConversationHistory(emptyList(), emptyList(), false),
                ),
                id,
                "message-$id",
                emptyList(),
                AiModelProfile.NORMAL,
                headless = headless,
                chatSource = chatSource,
            )
        return ToolExecutionContext(
            turn,
            chat.outputChannel,
            ReplyAttachmentCollector(
                conversationId.channelId,
                LocalWorkspaceFilesystem(paths),
                paths.sessionRoot,
            ),
        ) {}
    }

    private fun directory(path: String): Path = Files.createDirectories(root.resolve(path))
}

open class CatalogChat : ChatPlatformAdapter {
    override val platform = ChatPlatform.SLACK
    override val botUsername = "USIDEKICK"
    val output = CatalogOutput()
    open val outputChannel = OutputChannel(delivery = output, lifecycle = output, adapter = this)

    override suspend fun ingestFiles(
        conversationId: ConversationId,
        files: List<IncomingChatFile>,
    ) = files
}

class CatalogSlackChat(override val slackApiClient: CatalogSlackApi = CatalogSlackApi()) :
    CatalogChat(), SlackBackedChatPlatformAdapter

class CatalogSlackApi(private val users: Map<String, SlackUserInfoResponse> = emptyMap()) :
    SlackApiClient {
    val requestedUserIds = mutableListOf<String>()

    override suspend fun userInfo(userId: String): SlackUserInfoResponse {
        requestedUserIds += userId
        return users.getValue(userId)
    }

    override suspend fun channelInfo(channelId: String) = error("Unexpected channel lookup")
}

class CatalogDiscordChat : CatalogChat(), DiscordBackedChatPlatformAdapter {
    override val platform = ChatPlatform.DISCORD

    override suspend fun loadChannelHistory(source: ChatSourceScope, limit: Int, cursor: String?) =
        DiscordChannelHistoryPage(source.channelId, listOf(discordMessage()), null)

    override suspend fun loadThreadHistory(
        source: ChatSourceScope,
        threadId: String,
        limit: Int,
        cursor: String?,
    ) = DiscordThreadHistoryPage(source.channelId, threadId, listOf(discordMessage()), null)

    private fun discordMessage() =
        DiscordChannelHistoryMessage(
            "message",
            "2026-10-29T12:00:00Z",
            "user",
            "requester",
            false,
            "History",
            null,
        )
}

class CatalogOutput : TurnLifecycle, ResponseDelivery {
    val progress = mutableListOf<String?>()
    val statusMessages = mutableListOf<Pair<String, String>>()
    val statusRefreshes = mutableMapOf<String, () -> String>()

    override suspend fun begin() = Unit

    override fun progress(text: String?) {
        progress += text
    }

    override suspend fun reportStatus(text: String, key: String, refresh: (() -> String)?) {
        statusMessages += key to text
        statusRefreshes.remove(key)
        refresh?.let { statusRefreshes[key] = it }
    }

    override suspend fun end() = Unit

    override suspend fun markProcessing(event: ChatMessageEvent) = Unit

    override suspend fun markCompleted(event: ChatMessageEvent) = Unit

    override suspend fun markFailed(event: ChatMessageEvent) = Unit

    override suspend fun deliver(response: AgentResponse, metadata: ResponseMetadata) =
        PublishedMessage("reply", 1)
}

class CatalogSubagentRunner(private val onRun: suspend (ToolRegistry) -> Unit = {}) :
    SubagentRunner {
    val runIds = mutableListOf<RunId>()
    val registries = mutableListOf<ToolRegistry>()

    override suspend fun run(
        agentId: String,
        runId: RunId,
        subagentType: String,
        prompt: String,
        tools: ToolRegistry,
        conversation: ConversationContext,
        outputSchema: JsonObject?,
    ): AgentRunResult<String> {
        runIds += runId
        registries += tools
        onRun(tools)
        return AgentRunResult.Completed("Task completed", AgentUsageStats())
    }
}

class CatalogMcpRegistry(private val discover: () -> List<ConnectedMcpServer> = { emptyList() }) :
    McpServersRegistry {
    data class Discovery(
        val conversationId: ConversationId,
        val userId: String?,
        val workRoot: Path,
    )

    val discoveries = mutableListOf<Discovery>()

    override suspend fun connect(
        conversationId: ConversationId,
        userId: String?,
        workRoot: Path,
    ): List<ConnectedMcpServer> {
        discoveries += Discovery(conversationId, userId, workRoot)
        return discover()
    }
}

class CatalogMcpServer(
    override val tools: List<ToolRegistration<Path>>,
    override val id: String = "test",
    private val onClose: suspend () -> Unit = {},
) : ConnectedMcpServer {
    var closeCount = 0
        private set

    override suspend fun close() {
        onClose()
        closeCount++
    }
}

class ContextProbeTool(name: String, private val value: String) :
    Tool<JSONObject, String>(
        argsType = typeToken<JSONObject>(),
        resultType = typeToken<String>(),
        descriptor = ToolDescriptor(name, "Return the bound context"),
    ) {
    override suspend fun execute(args: JSONObject): String = value
}
