package com.github.uncomplexco.sidekick.testing

import ai.koog.agents.core.agent.context.AIAgentContext
import ai.koog.agents.core.agent.tools.AgentContextAwareTool
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.serialization.typeToken
import com.github.uncomplexco.sidekick.application.agent.AgentRunResult
import com.github.uncomplexco.sidekick.application.agent.koog.RunId
import com.github.uncomplexco.sidekick.application.agent.workspace.VirtualPaths
import com.github.uncomplexco.sidekick.application.chat.SubagentProgress
import com.github.uncomplexco.sidekick.application.chat.TurnLifecycle
import com.github.uncomplexco.sidekick.application.stats.AgentUsageStats
import com.github.uncomplexco.sidekick.application.tools.subagents.SubagentRunner
import com.github.uncomplexco.sidekick.application.turn.ConversationContext
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

class SubagentSessionProbe(private val observe: (String) -> Unit) :
    AgentContextAwareTool<SubagentSessionProbe.Args, String>(
        typeToken<Args>(),
        typeToken<String>(),
        "observe_session",
        "Observe the running session",
    ) {
    @Serializable class Args

    override suspend fun execute(args: Args, context: AIAgentContext): String {
        observe(context.runId)
        return "Observed"
    }
}

class RecordingSubagentRunner(
    private val result: String,
    private val usage: AgentUsageStats = AgentUsageStats(),
    private val onRun: () -> Unit = {},
) : SubagentRunner {
    val prompts = mutableListOf<String>()
    val subagentTypes = mutableListOf<String>()
    val agentIds = mutableListOf<String>()
    val runIds = mutableListOf<RunId>()
    val virtualPaths = mutableListOf<VirtualPaths>()
    val conversations = mutableListOf<ConversationContext>()

    override suspend fun run(
        agentId: String,
        runId: RunId,
        subagentType: String,
        prompt: String,
        tools: ToolRegistry,
        conversation: ConversationContext,
        outputSchema: JsonObject?,
    ): AgentRunResult<String> {
        onRun()
        agentIds += agentId
        runIds += runId
        virtualPaths += conversation.virtualPaths
        conversations += conversation
        subagentTypes += subagentType
        prompts += prompt
        return AgentRunResult.Completed(result, usage)
    }
}

class SubagentProgressRecorder(private val output: CatalogOutput = CatalogOutput()) :
    TurnLifecycle by output {
    val events = mutableListOf<SubagentProgress>()
    val progress
        get() = output.progress

    override suspend fun reportSubagent(progress: SubagentProgress) {
        events += progress
    }
}

class SubagentProgressChat : CatalogChat() {
    val recorder = SubagentProgressRecorder()
    override val outputChannel = super.outputChannel.copy(lifecycle = recorder)
}

class FailingSubagentRunner(
    private val failure: Exception = IllegalStateException("boom"),
    private val usage: AgentUsageStats = AgentUsageStats(),
) : SubagentRunner {
    override suspend fun run(
        agentId: String,
        runId: RunId,
        subagentType: String,
        prompt: String,
        tools: ToolRegistry,
        conversation: ConversationContext,
        outputSchema: JsonObject?,
    ): AgentRunResult<String> = AgentRunResult.Failed(failure, usage)
}

class CancellingSubagentRunner(private val cancellation: CancellationException) : SubagentRunner {
    override suspend fun run(
        agentId: String,
        runId: RunId,
        subagentType: String,
        prompt: String,
        tools: ToolRegistry,
        conversation: ConversationContext,
        outputSchema: JsonObject?,
    ): AgentRunResult<String> = throw cancellation
}
