package com.github.uncomplexco.sidekick.usecases

import com.github.uncomplexco.sidekick.application.chat.ChatDestination
import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.core.AutomationRun
import com.github.uncomplexco.sidekick.application.turn.TurnCoordinator
import com.github.uncomplexco.sidekick.application.turn.TurnTrigger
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
) {
    suspend fun run(
        run: AutomationRun,
        chat: ChatPlatformAdapter,
    ) {
        val automation = run.automation
        val startedAtMs = requireNotNull(automation.lastRunAt).toEpochMilli()
        val conversationId =
            ConversationId(run.project.uid, "automation_${automation.uid}_$startedAtMs")

        coroutineContext.ensureActive()
        val runId =
            withContext(NonCancellable) {
                transactions.inTransaction {
                    val startedAt = Instant.now()
                    val session =
                        sessions.insert(conversationId.lockKey(), automation.projectId, startedAt)
                    automationRuns.insert(automation.id, session.id, startedAt)
                }
            }

        var failure: Throwable? = null
        try {
            Loggers.AUTOMATIONS.info(
                "Started automation run: id={} automation={}",
                runId,
                automation.id,
            )
            coroutineContext.ensureActive()
            turnCoordinator.run(
                TurnTrigger.Automated(
                    conversationId = conversationId,
                    automation = automation,
                    chat = chat,
                    startedAtMs = startedAtMs,
                    destination = ChatDestination.Channel(run.project.externalRefId),
                )
            )
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            val finishedAt = Instant.now()
            try {
                withContext(NonCancellable) {
                    transactions.inTransaction { automationRuns.finish(runId, finishedAt) }
                }
                Loggers.AUTOMATIONS.info("Finished automation run: id={}", runId)
            } catch (error: Throwable) {
                val original = failure ?: throw error
                original.addSuppressed(error)
            }
        }
    }
}
