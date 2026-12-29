package com.github.uncomplexco.sidekick.testing

import ai.koog.agents.core.tools.ToolRegistry
import com.github.uncomplexco.sidekick.application.agent.AgentInbox
import com.github.uncomplexco.sidekick.application.agent.KoogConfig
import com.github.uncomplexco.sidekick.application.agent.tools.ToolCatalog
import com.github.uncomplexco.sidekick.application.agent.tools.ToolCatalogFactory
import com.github.uncomplexco.sidekick.application.agent.tools.ToolExecutionContext
import com.github.uncomplexco.sidekick.application.conversation.SessionMessage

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

val EmptyToolCatalogFactory = ToolCatalogFactory { _, _ -> EmptyToolCatalog }

private object EmptyToolCatalog : ToolCatalog {
    override suspend fun bindOrchestrator(context: ToolExecutionContext) = ToolRegistry {}

    override suspend fun bindDelegate(context: ToolExecutionContext) = ToolRegistry {}

    override suspend fun close() = Unit
}

class RecordingAgentInbox : AgentInbox {
    private var stopped = false

    fun requestStop() {
        stopped = true
    }

    override fun stopRequested() = stopped

    override suspend fun drain(): List<SessionMessage> = emptyList()
}
