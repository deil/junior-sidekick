package com.github.uncomplexco.sidekick.application.agent.koog

import ai.koog.agents.core.tools.SimpleTool
import ai.koog.agents.core.tools.ToolException
import ai.koog.serialization.typeToken
import kotlinx.serialization.Serializable

internal class UsageCountingTool :
    SimpleTool<UsageCountingTool.Args>(typeToken<Args>(), "inspect", "Inspect input") {
    var calls = 0
        private set

    @Serializable class Args

    override suspend fun execute(args: Args): String {
        calls++
        return "Inspected"
    }
}

internal class UsageFailingTool :
    SimpleTool<UsageCountingTool.Args>(
        typeToken<UsageCountingTool.Args>(),
        "inspect",
        "Inspect input",
    ) {
    override suspend fun execute(args: UsageCountingTool.Args): String =
        throw ToolException.ValidationFailure("Cannot inspect input")
}
