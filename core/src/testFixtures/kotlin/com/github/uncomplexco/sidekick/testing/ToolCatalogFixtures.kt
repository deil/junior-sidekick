package com.github.uncomplexco.sidekick.testing

import ai.koog.agents.core.tools.SimpleTool
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.serialization.typeToken
import com.github.uncomplexco.sidekick.application.agent.tools.ToolCatalog
import com.github.uncomplexco.sidekick.application.agent.tools.ToolCatalogFactory
import com.github.uncomplexco.sidekick.application.agent.tools.ToolExecutionContext
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.turn.ConversationContext
import com.github.uncomplexco.sidekick.application.turn.TurnContext
import kotlinx.serialization.Serializable

class RecordingToolCatalogFactory(private val createCatalog: () -> ToolCatalog) :
    ToolCatalogFactory {
    data class Creation(val conversation: ConversationContext, val requester: MessageAuthor?)

    private val recordedCreations = mutableListOf<Creation>()
    val creations: List<Creation>
        get() = recordedCreations

    override suspend fun create(
        conversation: ConversationContext,
        requester: MessageAuthor?,
    ): ToolCatalog {
        recordedCreations += Creation(conversation, requester)
        return createCatalog()
    }
}

class RecordingToolCatalog(private val bind: (ToolExecutionContext) -> ToolRegistry) : ToolCatalog {
    var closeCount = 0
        private set

    override suspend fun bindOrchestrator(context: ToolExecutionContext) = bind(context)

    override suspend fun bindDelegate(context: ToolExecutionContext) = bind(context)

    override suspend fun close() {
        closeCount++
    }
}

class ContextTools(private val onInspected: () -> Unit = {}) {
    private val inspectedTargets = mutableListOf<Pair<String, List<String>>>()
    val targets: List<Pair<String, List<String>>>
        get() = inspectedTargets

    fun bind(context: ToolExecutionContext) = ToolRegistry { tool(InspectTool(context.turn)) }

    private inner class InspectTool(private val ctx: TurnContext) :
        SimpleTool<InspectArgs>(typeToken<InspectArgs>(), "inspect", "Inspect the current input") {
        override suspend fun execute(args: InspectArgs): String {
            inspectedTargets += ctx.lastMessageId to ctx.sessionFiles.map { it.id }
            onInspected()
            return "inspected"
        }
    }

    @Serializable private class InspectArgs
}
