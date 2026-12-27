package com.github.uncomplexco.sidekick.adapters.spring

import com.github.uncomplexco.sidekick.application.core.AutomationService
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.application.utils.Loggers
import com.github.uncomplexco.sidekick.usecases.RunAutomationUsecase
import java.time.Instant
import org.springframework.scheduling.annotation.Scheduled

class AutomationsScheduler(
    private val automations: AutomationService,
    private val runAutomation: RunAutomationUsecase,
    private val scope: SidekickCoroutineScope,
) {
    @Scheduled(cron = "0 * * * * *")
    fun tick() {
        val claimed =
            try {
                automations.claimDueRuns(Instant.now())
            } catch (error: Exception) {
                Loggers.AUTOMATIONS.error("Failed to claim automations", error)
                return
            }

        claimed.forEach { run ->
            scope.launch {
                runCatching { runAutomation.run(run) }
                    .onFailure { error ->
                        Loggers.AUTOMATIONS.error(
                            "Automation failed: project={} uid={} name={}",
                            run.project.id,
                            run.automation.uid,
                            run.automation.name,
                            error,
                        )
                    }
            }
        }
    }
}
