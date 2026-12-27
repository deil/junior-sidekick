package com.github.uncomplexco.sidekick.usecases

import com.github.uncomplexco.sidekick.application.agent.skills.SkillsCatalog
import com.github.uncomplexco.sidekick.application.agent.skills.detectUserSkillInvocation
import com.github.uncomplexco.sidekick.application.chat.ChatDestination
import com.github.uncomplexco.sidekick.application.chat.ChatMessageEvent
import com.github.uncomplexco.sidekick.application.chat.OutputChannel
import com.github.uncomplexco.sidekick.application.chat.TurnLifecycle
import com.github.uncomplexco.sidekick.application.context.ProjectConfigurationException
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.conversation.ExplicitSkillInvocation
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.conversation.SessionManager
import com.github.uncomplexco.sidekick.application.conversation.SessionMessage
import com.github.uncomplexco.sidekick.application.conversation.SessionMessageRole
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
import kotlin.time.TimeSource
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
    private val sessionManager: SessionManager,
    private val skills: SkillsCatalog,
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
            runTurn(conversationId, automation, output, claimedAtMs)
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

    private suspend fun runTurn(
        conversationId: ConversationId,
        automation: Automation,
        output: OutputChannel,
        claimedAtMs: Long,
    ) {
        try {
            val turnStartedAt = TimeSource.Monotonic.markNow()
            val project = sessionManager.resolveProjectContext(conversationId)
            val currentMessage = automationMessage(automation, conversationId.threadId, claimedAtMs)
            val turn =
                sessionManager.recordIncomingMessages(
                    conversationId = conversationId,
                    seedHistory = false,
                    historyLoader = { emptyList() },
                    messages = listOf(currentMessage),
                    files = emptyList(),
                    project = project,
                    headless = true,
                )
            turnCoordinator.executeAgentTurn(turn, output, turnStartedAt)
        } catch (error: ProjectConfigurationException) {
            Loggers.TURN_EXECUTOR.warn("Turn rejected: {}", error.message, error)
            output.delivery.deliverRuntimeFailure(error)
        }
    }

    private fun automationMessage(
        automation: Automation,
        messageId: String,
        claimedAtMs: Long,
    ): SessionMessage =
        SessionMessage(
            id = messageId,
            role = SessionMessageRole.USER,
            author =
                MessageAuthor(
                    username = "automation-${automation.uid}",
                    fullName = automation.name,
                ),
            text = automation.instructions,
            createdAtMs = claimedAtMs,
            explicitSkillInvocation =
                detectUserSkillInvocation(automation.instructions, skills.catalog())?.let {
                    ExplicitSkillInvocation(it.skill.name)
                },
        )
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
