package com.github.uncomplexco.sidekick.application.agent.koog

import ai.koog.agents.chatMemory.feature.ChatHistoryProvider
import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.agent.AgentInbox
import com.github.uncomplexco.sidekick.application.agent.AgentTurnExecutor
import com.github.uncomplexco.sidekick.application.agent.KoogConfig
import com.github.uncomplexco.sidekick.application.agent.TurnExecutionResult
import com.github.uncomplexco.sidekick.application.agent.tools.ToolCatalogFactory
import com.github.uncomplexco.sidekick.application.chat.OutputChannel
import com.github.uncomplexco.sidekick.application.context.SystemPromptBuilder
import com.github.uncomplexco.sidekick.application.context.TurnPromptBuilder
import com.github.uncomplexco.sidekick.application.conversation.SessionMessage
import com.github.uncomplexco.sidekick.application.turn.TurnContext
import com.github.uncomplexco.sidekick.application.turn.checkpoints.TurnCheckpointPersistence
import com.github.uncomplexco.sidekick.ports.filesystem.WorkspaceFilesystemFactory
import org.springframework.stereotype.Component

@Component
class KoogAgentTurnExecutor(
    private val config: AgentConfig,
    private val koogConfig: KoogConfig,
    private val systemPromptBuilder: SystemPromptBuilder,
    private val turnPromptBuilder: TurnPromptBuilder,
    private val toolCatalogFactory: ToolCatalogFactory,
    private val chatHistoryProvider: ChatHistoryProvider,
    private val checkpointPersistence: TurnCheckpointPersistence,
    private val filesystems: WorkspaceFilesystemFactory,
) : AgentTurnExecutor {
    override suspend fun execute(
        context: TurnContext,
        input: List<SessionMessage>,
        output: OutputChannel,
        inbox: AgentInbox,
    ): TurnExecutionResult {
        val agent =
            SidekickAgent(
                config,
                koogConfig,
                systemPromptBuilder,
                turnPromptBuilder,
                toolCatalogFactory,
                chatHistoryProvider,
                checkpointPersistence,
                filesystems,
                context = context,
                inbox = inbox,
                output = output,
            )
        return agent.run(input)
    }
}
