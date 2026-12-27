package com.github.uncomplexco.sidekick.adapters.slack

import com.github.uncomplexco.sidekick.adapters.files.FilesystemConversationStateStore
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
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SlackAutomationDispatcherTest {
    @TempDir lateinit var dir: Path

    @Test
    fun `scheduled run posts only its root reply and records its finish`() = runTest {
        val fixture = automationFixture(dir, projectExternalRefId = "C999")
        val config = fixture.config
        fixture.service.create(
            "C123",
            CreateAutomation("Report", null, "Run report", scheduledTrigger("* * * * *", "UTC")),
        )
        val run = fixture.service.claimDueRuns(Instant.parse("2024-01-01T00:00:00Z")).single()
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
                { _, output, _ ->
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
        val dispatcher =
            SlackAutomationDispatcher(
                RunAutomationUsecase(
                    coordinator,
                    fixture.sessions,
                    fixture.automationRuns,
                    fixture.transactions,
                    turnFactory,
                    sessionManager,
                    skills,
                )
            )

        dispatcher.dispatch(run)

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
        assertEquals(run.automation.id, persisted.automationId)
        assertEquals(session.id, persisted.sessionId)
        assertEquals(session.startedAt, persisted.startedAt)
        assertEquals(persisted.copy(finishedAt = null), runDuringExecution)
        assertTrue(assertNotNull(persisted.finishedAt) >= persisted.startedAt)
    }
}
