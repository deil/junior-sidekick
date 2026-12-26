package com.github.uncomplexco.sidekick.application.agent

import com.github.uncomplexco.sidekick.application.chat.OutputChannel
import com.github.uncomplexco.sidekick.application.turn.RecordedTurn

fun interface AgentTurnExecutor {
    suspend fun execute(
        turn: RecordedTurn,
        output: OutputChannel,
        inbox: AgentInbox,
    ): TurnExecutionResult
}
