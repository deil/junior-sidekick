package com.github.uncomplexco.sidekick.application.agent

import com.github.uncomplexco.sidekick.application.chat.OutputChannel
import com.github.uncomplexco.sidekick.application.conversation.SessionMessage
import com.github.uncomplexco.sidekick.application.turn.TurnContext

fun interface AgentTurnExecutor {
    suspend fun execute(
        context: TurnContext,
        input: List<SessionMessage>,
        output: OutputChannel,
        inbox: AgentInbox,
    ): TurnExecutionResult
}
