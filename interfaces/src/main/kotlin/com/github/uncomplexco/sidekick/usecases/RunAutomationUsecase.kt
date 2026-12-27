package com.github.uncomplexco.sidekick.usecases

import com.github.uncomplexco.sidekick.application.chat.ChatDestination
import com.github.uncomplexco.sidekick.application.chat.ChatMessageEvent
import com.github.uncomplexco.sidekick.application.chat.TurnLifecycle
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.core.Automation
import com.github.uncomplexco.sidekick.application.core.AutomationRun
import com.github.uncomplexco.sidekick.application.turn.TurnCoordinator
import com.github.uncomplexco.sidekick.application.turn.TurnFactory
import com.github.uncomplexco.sidekick.application.utils.Loggers
import com.github.uncomplexco.sidekick.ports.AutomationRunsRepository
import com.github.uncomplexco.sidekick.ports.SessionsRepository
import com.github.uncomplexco.sidekick.ports.TransactionRunner
import java.time.Instant
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.springframework.stereotype.Component

@Component
class RunAutomationUsecase(
    private val turnCoordinator: TurnCoordinator,
    private val sessions: SessionsRepository,
    private val automationRuns: AutomationRunsRepository,
    private val transactions: TransactionRunner,
    private val turnFactory: TurnFactory,
) {
    suspend fun run(run: AutomationRun) {
        val automation = run.automation
        val claimedAtMs = requireNotNull(automation.lastRunAt).toEpochMilli()
        val conversationId =
            ConversationId(run.project.uid, "automation_${automation.uid}_$claimedAtMs")
        val lifecycle =
            AutomationRunLifecycle(
                conversationId,
                automation,
                sessions,
                automationRuns,
                transactions,
            )

        coroutineContext.ensureActive()
        var failure: Throwable? = null
        try {
            lifecycle.begin()
            coroutineContext.ensureActive()
            val output =
                turnFactory.automation(
                    run.project.adapter,
                    ChatDestination.Channel(run.project.externalRefId),
                    lifecycle,
                )
            turnCoordinator.runAutomation(
                conversationId = conversationId,
                automation = automation,
                output = output,
                claimedAtMs = claimedAtMs,
            )
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            try {
                lifecycle.end()
            } catch (error: Throwable) {
                val original = failure ?: throw error
                original.addSuppressed(error)
            }
        }
    }
}

private class AutomationRunLifecycle(
    private val conversationId: ConversationId,
    private val automation: Automation,
    private val sessions: SessionsRepository,
    private val automationRuns: AutomationRunsRepository,
    private val transactions: TransactionRunner,
) : TurnLifecycle {
    private var runId: Long? = null

    override suspend fun begin() {
        withContext(NonCancellable) {
            runId = transactions.inTransaction {
                val startedAt = Instant.now()
                val session =
                    sessions.insert(conversationId.lockKey(), automation.projectId, startedAt)
                automationRuns.insert(automation.id, session.id, startedAt)
            }
        }
        Loggers.AUTOMATIONS.info(
            "Started automation run: id={} automation={}",
            runId,
            automation.id,
        )
    }

    override suspend fun end() {
        val id = runId ?: return
        val finishedAt = Instant.now()
        withContext(NonCancellable) {
            transactions.inTransaction { automationRuns.finish(id, finishedAt) }
        }
        Loggers.AUTOMATIONS.info("Finished automation run: id={}", id)
    }

    override fun progress(text: String?) = Unit

    override suspend fun markProcessing(event: ChatMessageEvent) = Unit

    override suspend fun markCompleted(event: ChatMessageEvent) = Unit

    override suspend fun markFailed(event: ChatMessageEvent) = Unit
}
