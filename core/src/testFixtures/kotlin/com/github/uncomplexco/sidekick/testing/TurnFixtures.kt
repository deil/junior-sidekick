package com.github.uncomplexco.sidekick.testing

import ai.koog.agents.core.tools.ToolRegistry
import com.github.uncomplexco.sidekick.application.agent.KoogConfig
import com.github.uncomplexco.sidekick.application.agent.koog.ConnectedMcpServer
import com.github.uncomplexco.sidekick.application.agent.koog.McpServersRegistry
import com.github.uncomplexco.sidekick.application.agent.tools.AgentToolCatalog
import com.github.uncomplexco.sidekick.application.agent.tools.ToolExecutionContext
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import java.nio.file.Path

fun testKoogConfig() =
    KoogConfig(
        openRouterApiKey = "test",
        openRouterAppTitle = "Sidekick",
        openRouterAppUrl = "",
        fastModel = "test",
        fastProvider = "test",
        fastReasoningEffort = "low",
        defaultModel = "test",
        defaultProvider = "test",
        defaultReasoningEffort = "low",
        ultrathinkModel = "test",
        ultrathinkProvider = "test",
        ultrathinkReasoningEffort = "low",
        imageModel = "test",
        maxAgentIterations = 10,
    )

object EmptyAgentToolCatalog : AgentToolCatalog {
    override suspend fun bindOrchestrator(context: ToolExecutionContext) = ToolRegistry {}

    override suspend fun bindDelegate(context: ToolExecutionContext) = ToolRegistry {}
}

object EmptyMcpServersRegistry : McpServersRegistry {
    override suspend fun connect(
        conversationId: ConversationId,
        userId: String?,
        workRoot: Path,
    ): List<ConnectedMcpServer> = emptyList()
}
