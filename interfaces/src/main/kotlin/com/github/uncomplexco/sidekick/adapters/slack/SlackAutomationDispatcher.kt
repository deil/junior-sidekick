package com.github.uncomplexco.sidekick.adapters.slack

import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.chat.ChatDestination
import com.github.uncomplexco.sidekick.application.core.AutomationRun
import com.github.uncomplexco.sidekick.ports.AutomationDispatcher
import com.github.uncomplexco.sidekick.usecases.RunAutomationUsecase
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component

@Component
@ConditionalOnProperty(
    prefix = "adapters.chat",
    name = ["platform"],
    havingValue = "slack",
    matchIfMissing = true,
)
@ConditionalOnExpression(
    $$"'${adapters.slack.bot.token:}' != '' and '${adapters.slack.bot.signing-secret:}' != ''"
)
class SlackAutomationDispatcher
internal constructor(
    private val slack: SlackPlatformService,
    private val agentConfig: AgentConfig,
    private val runAutomation: RunAutomationUsecase,
) : AutomationDispatcher {
    override suspend fun dispatch(run: AutomationRun) {
        runAutomation.run(
            run = run,
            chat =
                AutomationSlackChatPlatformAdapter(
                    slack,
                    ChatDestination.Channel(run.project.externalRefId),
                    agentConfig.botUsername!!,
                ),
        )
    }
}
