package com.github.uncomplexco.sidekick.adapters.slack

import com.github.uncomplexco.sidekick.adapters.files.FilesystemConversationStateStore
import com.github.uncomplexco.sidekick.application.agent.AgentResponse
import com.github.uncomplexco.sidekick.application.agent.TurnExecutionResult
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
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
import com.github.uncomplexco.sidekick.testing.StubSkillsCatalog
import com.github.uncomplexco.sidekick.testing.automationFixture
import com.github.uncomplexco.sidekick.testing.virtualPathsFactory
import com.github.uncomplexco.sidekick.usecases.RunAutomationUsecase
import java.nio.file.Path
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class AutomationSlackChatPlatformAdapterTest {
    @TempDir lateinit var dir: Path

    @Test
    fun `posts scheduled reply at the root of the project external channel`() = runTest {
        val fixture = automationFixture(dir, projectExternalRefId = "C999")
        val config = fixture.config.apply { botUsername = "USIDEKICK" }
        fixture.service.create(
            "C123",
            CreateAutomation("Report", null, "Run report", scheduledTrigger("* * * * *", "UTC")),
        )
        val run = fixture.service.claimDueRuns(Instant.parse("2024-01-01T00:00:00Z")).single()
        val api = SlackActivityApi { 0L }
        val coordinator =
            TurnCoordinator(
                SessionManager(
                    FilesystemConversationStateStore(config, ChatPlatform.SLACK),
                    virtualPathsFactory(config, ChatPlatform.SLACK),
                    SessionContextCompactor { _, _, _ -> error("No compaction expected") },
                    ProjectContexts(),
                ),
                TurnParticipation(config, DeterministicParticipationClassifier()) {
                    error("No classification expected")
                },
                { _, _, _, _ ->
                    TurnExecutionResult.Completed(
                        AgentResponse("scheduled result"),
                        AgentStats("normal", AgentUsageStats()),
                    )
                },
                StubSkillsCatalog(),
            )
        val dispatcher =
            SlackAutomationDispatcher(
                slackPlatformForOutputTests(api.client, SidekickCoroutineScope(backgroundScope)),
                config,
                RunAutomationUsecase(
                    coordinator,
                    fixture.sessions,
                    fixture.automationRuns,
                    fixture.transactions,
                ),
            )

        dispatcher.dispatch(run)

        val reply = api.replies.single()
        assertEquals("C999", reply.channel)
        assertEquals("scheduled result", reply.text)
        assertNull(reply.threadTs)
        assertEquals(emptyList(), api.calls)
    }
}
