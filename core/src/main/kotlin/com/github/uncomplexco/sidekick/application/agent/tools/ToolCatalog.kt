package com.github.uncomplexco.sidekick.application.agent.tools

import ai.koog.agents.core.tools.ToolBase
import ai.koog.agents.core.tools.ToolRegistry
import com.github.uncomplexco.sidekick.application.chat.OutputChannel
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.stats.AgentUsageStats
import com.github.uncomplexco.sidekick.application.turn.ConversationContext
import com.github.uncomplexco.sidekick.application.turn.ReplyAttachmentCollector
import com.github.uncomplexco.sidekick.application.turn.TurnContext

enum class ToolAccess {
    SHARED,
    ORCHESTRATOR_ONLY,
}

data class ToolRegistration<C>(
    val id: String,
    val access: ToolAccess,
    val bind: (C) -> List<ToolBase<*, *>>,
)

data class ToolExecutionContext(
    val turn: TurnContext,
    val output: OutputChannel,
    val replyAttachments: ReplyAttachmentCollector,
    val delegationDepth: Int = 0,
    val onSubagentCompleted: (AgentUsageStats) -> Unit,
)

interface ToolCatalog {
    suspend fun bindOrchestrator(context: ToolExecutionContext): ToolRegistry

    suspend fun bindDelegate(context: ToolExecutionContext): ToolRegistry

    suspend fun close(): Unit
}

fun interface ToolCatalogFactory {
    suspend fun create(conversation: ConversationContext, requester: MessageAuthor?): ToolCatalog
}
