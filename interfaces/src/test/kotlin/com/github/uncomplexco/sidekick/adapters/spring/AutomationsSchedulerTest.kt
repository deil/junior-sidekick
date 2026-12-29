package com.github.uncomplexco.sidekick.adapters.spring

import com.github.uncomplexco.sidekick.adapters.files.FilesystemConversationStateStore
import com.github.uncomplexco.sidekick.adapters.slack.SlackActivityApi
import com.github.uncomplexco.sidekick.adapters.slack.slackTurnFactoryForOutputTests
import com.github.uncomplexco.sidekick.application.agent.AgentResponse
import com.github.uncomplexco.sidekick.application.agent.TurnExecutionResult
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.SubagentProgress
import com.github.uncomplexco.sidekick.application.chat.SubagentStatus
import com.github.uncomplexco.sidekick.application.chat.TodoProgress
import com.github.uncomplexco.sidekick.application.context.ProjectContexts
import com.github.uncomplexco.sidekick.application.context.SessionContextCompactor
import com.github.uncomplexco.sidekick.application.conversation.SessionManager
import com.github.uncomplexco.sidekick.application.core.CreateAutomation
import com.github.uncomplexco.sidekick.application.core.scheduledTrigger
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.application.stats.AgentStats
import com.github.uncomplexco.sidekick.application.stats.AgentUsageStats
import com.github.uncomplexco.sidekick.application.turn.DeterministicParticipationClassifier
import com.github.uncomplexco.sidekick.application.turn.TurnCoordinator
import com.github.uncomplexco.sidekick.application.turn.TurnParticipation
import com.github.uncomplexco.sidekick.testing.CommittedAutomationRun
import com.github.uncomplexco.sidekick.testing.StubSkillsCatalog
import com.github.uncomplexco.sidekick.testing.automationFixture
import com.github.uncomplexco.sidekick.testing.virtualPathsFactory
import com.github.uncomplexco.sidekick.usecases.RunAutomationUsecase
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class AutomationsSchedulerTest {
    @TempDir lateinit var dir: Path

    @Test
    fun `tick claims and completes a Slack automation with one root reply`() = runTest {
        val fixture = automationFixture(dir, projectExternalRefId = "C999")
        val config = fixture.config
        val created =
            fixture.service.create(
                "C123",
                CreateAutomation(
                    "Report",
                    null,
                    "Run report",
                    scheduledTrigger("* * * * *", "UTC"),
                ),
            )
        val api = SlackActivityApi { 0L }
        val turnFactory =
            slackTurnFactoryForOutputTests(api.client, SidekickCoroutineScope(backgroundScope))
        var runDuringExecution: CommittedAutomationRun? = null
        val sessionManager =
            SessionManager(
                FilesystemConversationStateStore(config, ChatPlatform.SLACK),
                virtualPathsFactory(config, ChatPlatform.SLACK),
                SessionContextCompactor { _, _, _ -> error("No compaction expected") },
                ProjectContexts(),
            )
        val skills = StubSkillsCatalog()
        val coordinator =
            TurnCoordinator(
                sessionManager,
                TurnParticipation(config, DeterministicParticipationClassifier()) {
                    error("No classification expected")
                },
                { _, _, output, _ ->
                    runDuringExecution = fixture.committedAutomationRuns().single()
                    output.lifecycle.progress("Preparing report")
                    output.lifecycle.reportStatus("Checking sources")
                    output.lifecycle.reportTodos(
                        TodoProgress("Run report\n\n∗ Check sources", "_todos_")
                    )
                    output.lifecycle.reportSubagent(
                        SubagentProgress(
                            "agent-1",
                            "Check sources",
                            "general",
                            SubagentStatus.ACTIVE,
                        )
                    )
                    TurnExecutionResult.Completed(
                        AgentResponse("scheduled result"),
                        AgentStats("normal", AgentUsageStats()),
                    )
                },
                skills,
                turnFactory,
            )
        val runAutomation =
            RunAutomationUsecase(
                coordinator,
                fixture.sessions,
                fixture.automationRuns,
                fixture.transactions,
                turnFactory,
                sessionManager,
                skills,
            )

        coroutineScope {
            AutomationsScheduler(fixture.service, runAutomation, SidekickCoroutineScope(this))
                .tick()
        }

        val stored = fixture.repository.load(fixture.projectId).single()
        assertEquals(created.id, stored.id)
        assertNotNull(stored.lastRunAt)

        val reply = api.replies.single()
        assertEquals("C999", reply.channel)
        assertEquals("scheduled result", reply.text)
        assertNull(reply.threadTs)
        assertEquals(listOf("scheduled result"), api.postAttempts.map { it.text })
        assertEquals(emptyList(), api.editAttempts)
        assertEquals(emptyList(), api.calls)
        assertEquals(emptyList(), api.reactions)

        val persisted = fixture.committedAutomationRuns().single()
        val session = fixture.committedSessions().single()
        assertEquals(created.id, persisted.automationId)
        assertEquals(fixture.projectId, session.projectId)
        assertEquals(session.id, persisted.sessionId)
        assertEquals(session.startedAt, persisted.startedAt)
        assertEquals(persisted.copy(finishedAt = null), runDuringExecution)
        assertTrue(assertNotNull(persisted.finishedAt) >= persisted.startedAt)
    }
}
