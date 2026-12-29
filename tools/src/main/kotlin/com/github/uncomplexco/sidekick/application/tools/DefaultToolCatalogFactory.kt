package com.github.uncomplexco.sidekick.application.tools

import ai.koog.agents.core.tools.ToolRegistry
import com.github.uncomplexco.sidekick.adapters.git.WorkspaceGitFactory
import com.github.uncomplexco.sidekick.adapters.spring.SandboxExecutorFactory
import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.agent.skills.SkillsCatalog
import com.github.uncomplexco.sidekick.application.agent.tools.ToolAccess
import com.github.uncomplexco.sidekick.application.agent.tools.ToolCatalog
import com.github.uncomplexco.sidekick.application.agent.tools.ToolCatalogFactory
import com.github.uncomplexco.sidekick.application.agent.tools.ToolExecutionContext
import com.github.uncomplexco.sidekick.application.agent.tools.ToolRegistration
import com.github.uncomplexco.sidekick.application.agent.workspace.parseVirtualPath
import com.github.uncomplexco.sidekick.application.chat.DiscordBackedChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.chat.SlackBackedChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.conversation.ConversationStateStore
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.core.AutomationService
import com.github.uncomplexco.sidekick.application.core.TaskRecorder
import com.github.uncomplexco.sidekick.application.runtime.SharedContext
import com.github.uncomplexco.sidekick.application.stats.WeeklyStatsService
import com.github.uncomplexco.sidekick.application.tools.automations.AutomationTools
import com.github.uncomplexco.sidekick.application.tools.bash.BashToolConfig
import com.github.uncomplexco.sidekick.application.tools.bash.BashTools
import com.github.uncomplexco.sidekick.application.tools.discord.discordTools
import com.github.uncomplexco.sidekick.application.tools.files.ReplyAttachmentTools
import com.github.uncomplexco.sidekick.application.tools.files.WorkspaceFileTools
import com.github.uncomplexco.sidekick.application.tools.git.GitTools
import com.github.uncomplexco.sidekick.application.tools.mcp.ConnectedMcpServer
import com.github.uncomplexco.sidekick.application.tools.mcp.McpAuthTools
import com.github.uncomplexco.sidekick.application.tools.mcp.McpServersRegistry
import com.github.uncomplexco.sidekick.application.tools.mcp.McpStatusTools
import com.github.uncomplexco.sidekick.application.tools.mcp.McpToolsConfig
import com.github.uncomplexco.sidekick.application.tools.skills.SkillTools
import com.github.uncomplexco.sidekick.application.tools.skills.SkillsManagementTools
import com.github.uncomplexco.sidekick.application.tools.slack.SlackCanvasTools
import com.github.uncomplexco.sidekick.application.tools.slack.SlackChannelTools
import com.github.uncomplexco.sidekick.application.tools.slack.SlackFileTools
import com.github.uncomplexco.sidekick.application.tools.slack.SlackHistoryTools
import com.github.uncomplexco.sidekick.application.tools.slack.SlackReactionTools
import com.github.uncomplexco.sidekick.application.tools.slack.SlackUserTools
import com.github.uncomplexco.sidekick.application.tools.stats.StatsTools
import com.github.uncomplexco.sidekick.application.tools.subagents.SubagentCatalogProvider
import com.github.uncomplexco.sidekick.application.tools.subagents.SubagentRunner
import com.github.uncomplexco.sidekick.application.tools.subagents.TaskTool
import com.github.uncomplexco.sidekick.application.tools.system.ConversationIntelligenceLevelTools
import com.github.uncomplexco.sidekick.application.tools.system.SystemTools
import com.github.uncomplexco.sidekick.application.tools.todos.TodoTool
import com.github.uncomplexco.sidekick.application.tools.web.WebFetchTools
import com.github.uncomplexco.sidekick.application.turn.ConversationContext
import com.github.uncomplexco.sidekick.ports.ProjectsRepository
import com.github.uncomplexco.sidekick.ports.filesystem.WorkspaceFilesystemFactory
import com.github.uncomplexco.sidekick.tools.SidekickToolContext
import com.github.uncomplexco.sidekick.tools.SidekickToolProvider
import java.nio.file.Path
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

private const val MAX_DELEGATION_DEPTH = 2

@Component
class DefaultToolCatalogFactory(
    sharedContext: SharedContext,
    agentConfig: AgentConfig,
    skills: SkillsCatalog,
    private val mcpToolsConfig: McpToolsConfig,
    mcpAuthTools: McpAuthTools,
    bashToolConfig: BashToolConfig,
    workspaceGitFactory: WorkspaceGitFactory,
    sandboxExecutorFactory: SandboxExecutorFactory,
    workspaceFilesystemFactory: WorkspaceFilesystemFactory,
    conversationStateStore: ConversationStateStore,
    automations: AutomationService,
    weeklyStats: WeeklyStatsService,
    private val subagentRunner: SubagentRunner,
    private val subagents: SubagentCatalogProvider,
    sidekickToolProviders: List<SidekickToolProvider>,
    projects: ProjectsRepository,
    private val taskRecorder: TaskRecorder,
    private val mcpServersRegistry: McpServersRegistry,
) : ToolCatalogFactory {
    private val sharedRegistrations =
        listOf<ToolRegistration<ToolExecutionContext>>(
            ToolRegistration("system", ToolAccess.SHARED) { SystemTools().asTools() },
            ToolRegistration("stats", ToolAccess.SHARED) { StatsTools(weeklyStats).asTools() },
            ToolRegistration("workspace", ToolAccess.SHARED) {
                WorkspaceFileTools(
                        it.turn.conversation.conversationId.channelId,
                        workspaceFilesystemFactory.create(it.turn.conversation.virtualPaths),
                    )
                    .asTools()
            },
            ToolRegistration("bash", ToolAccess.SHARED) {
                if (bashToolConfig.enabled) {
                    BashTools(
                            bashToolConfig,
                            it.turn.conversation.conversationId.channelId,
                            sandboxExecutorFactory.create(it.turn.conversation.virtualPaths),
                        )
                        .asTools()
                } else emptyList()
            },
            ToolRegistration("web", ToolAccess.SHARED) {
                WebFetchTools(agentConfig.name).asTools()
            },
            ToolRegistration("skills", ToolAccess.SHARED) {
                SkillTools(skills, it.turn.conversation.virtualPaths, it.turn.conversation.project)
                    .asTools()
            },
            ToolRegistration("skills-reload", ToolAccess.ORCHESTRATOR_ONLY) {
                SkillsManagementTools(skills).asTools()
            },
            ToolRegistration("git", ToolAccess.SHARED) {
                GitTools(
                        it.turn.conversation.conversationId.channelId,
                        workspaceGitFactory.create(it.turn.conversation.virtualPaths),
                    )
                    .asTools()
            },
            ToolRegistration("discord-history", ToolAccess.SHARED) {
                val chat = it.output.adapter
                val source = it.turn.chatSource
                if (chat is DiscordBackedChatPlatformAdapter && source != null) {
                    discordTools(chat, source)
                } else emptyList()
            },
            ToolRegistration("slack-read", ToolAccess.SHARED) {
                val chat = it.output.adapter
                if (chat is SlackBackedChatPlatformAdapter) {
                    SlackChannelTools(sharedContext.slackClient).asTools() +
                        SlackHistoryTools(sharedContext.slackClient, it.turn, projects)
                            .asLlmTools() +
                        SlackUserTools(sharedContext.slackClient, chat.slackApiClient)
                            .asLlmTools() +
                        SlackFileTools(
                                it.turn,
                                workspaceFilesystemFactory.create(
                                    it.turn.conversation.virtualPaths
                                ),
                            )
                            .asTools()
                } else emptyList()
            },
        )

    private val orchestratorAndExtensionRegistrations =
        listOf<ToolRegistration<ToolExecutionContext>>(
            ToolRegistration("slack-output", ToolAccess.ORCHESTRATOR_ONLY) {
                if (it.output.adapter is SlackBackedChatPlatformAdapter) {
                    ReplyAttachmentTools(it.replyAttachments).asTools() +
                        SlackCanvasTools(
                                sharedContext.slackClient,
                                it.turn.conversation.conversationId,
                            )
                            .asTools() +
                        SlackReactionTools(sharedContext.slackClient, it.turn).asTools()
                } else emptyList()
            },
            ToolRegistration("automations", ToolAccess.ORCHESTRATOR_ONLY) {
                if (it.output.adapter is SlackBackedChatPlatformAdapter) {
                    AutomationTools(it.turn.conversation.conversationId.channelId, automations)
                        .asLlmTools()
                } else emptyList()
            },
            ToolRegistration("session-settings", ToolAccess.ORCHESTRATOR_ONLY) {
                if (it.output.adapter is SlackBackedChatPlatformAdapter) {
                    ConversationIntelligenceLevelTools(
                            sharedContext.slackClient,
                            it.turn,
                            conversationStateStore,
                        )
                        .asTools()
                } else emptyList()
            },
            ToolRegistration("mcp-auth", ToolAccess.ORCHESTRATOR_ONLY) {
                mcpAuthTools.asTools(it.output.delivery)
            },
        ) +
            sidekickToolProviders.flatMap { provider ->
                provider.registrations().map { registration ->
                    ToolRegistration(
                        registration.id,
                        registration.access,
                    ) { execution: ToolExecutionContext ->
                        registration.bind(
                            SidekickToolContext { path ->
                                Path.of(
                                        parseVirtualPath(
                                            path,
                                            execution.turn.conversation.virtualPaths,
                                        )
                                    )
                                    .toAbsolutePath()
                                    .normalize()
                            }
                        )
                    }
                }
            }

    override suspend fun create(
        conversation: ConversationContext,
        requester: MessageAuthor?,
    ): ToolCatalog {
        val servers =
            mcpServersRegistry.connect(
                conversation.conversationId,
                requester?.username,
                conversation.virtualPaths.workRoot,
            )

        return TurnToolCatalog(servers)
    }

    private inner class TurnToolCatalog(private val servers: List<ConnectedMcpServer>) :
        ToolCatalog {
        private val statusTools = McpStatusTools(servers, mcpToolsConfig.servers)

        private val registrations =
            sharedRegistrations +
                listOf<ToolRegistration<ToolExecutionContext>>(
                    ToolRegistration("mcp-status", ToolAccess.SHARED) {
                        statusTools.asTools()
                    },
                    ToolRegistration("task", ToolAccess.SHARED) { execution ->
                        if (execution.delegationDepth >= MAX_DELEGATION_DEPTH)
                            return@ToolRegistration emptyList()

                        listOf(
                            TaskTool(
                                subagentRunner,
                                taskRecorder,
                                execution.turn,
                                execution.output.lifecycle,
                                subagents.catalog().subagents,
                                execution.onSubagentCompleted,
                                bindTools = { child -> bindDelegate(execution.copy(turn = child)) },
                                subagentOutput =
                                    if (execution.delegationDepth == 0 && !execution.turn.headless)
                                        execution.output.lifecycle
                                    else null,
                            )
                        )
                    },
                ) +
                orchestratorAndExtensionRegistrations +
                servers.flatMap { server ->
                    server.tools.map { registration ->
                        ToolRegistration<ToolExecutionContext>(
                            registration.id,
                            registration.access,
                        ) {
                            registration.bind(it.turn.conversation.virtualPaths.workRoot)
                        }
                    }
                }

        override suspend fun bindOrchestrator(context: ToolExecutionContext): ToolRegistry =
            bind(context, orchestrator = true)

        override suspend fun bindDelegate(context: ToolExecutionContext): ToolRegistry =
            bind(context.copy(delegationDepth = context.delegationDepth + 1), orchestrator = false)

        override suspend fun close() {
            servers.forEach { it.close() }
        }

        private fun bind(context: ToolExecutionContext, orchestrator: Boolean): ToolRegistry {
            val tools =
                registrations
                    .filter { orchestrator || it.access == ToolAccess.SHARED }
                    .flatMap { it.bind(context) } +
                    TodoTool(
                        if (orchestrator && !context.turn.headless) context.output.lifecycle
                        else null
                    )
            val registry = ToolRegistry { tools(tools) }
            log.info(
                "Bound {} tools for {} execution {}",
                tools.size,
                if (orchestrator) "orchestrator" else "delegate",
                context.turn.turnId,
            )
            return registry
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger(DefaultToolCatalogFactory::class.java)
    }
}
