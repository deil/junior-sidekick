package com.github.uncomplexco.sidekick.usecases

import com.github.uncomplexco.sidekick.adapters.files.FilesystemConversationStateStore
import com.github.uncomplexco.sidekick.application.agent.AgentResponse
import com.github.uncomplexco.sidekick.application.agent.AgentTurnExecutor
import com.github.uncomplexco.sidekick.application.agent.TurnExecutionResult
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.context.ProjectContexts
import com.github.uncomplexco.sidekick.application.context.SessionContextCompactor
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.conversation.SessionManager
import com.github.uncomplexco.sidekick.application.conversation.SessionMessage
import com.github.uncomplexco.sidekick.application.conversation.SessionMessageRole
import com.github.uncomplexco.sidekick.application.core.AutomationRun
import com.github.uncomplexco.sidekick.application.core.CreateAutomation
import com.github.uncomplexco.sidekick.application.core.Session
import com.github.uncomplexco.sidekick.application.core.scheduledTrigger
import com.github.uncomplexco.sidekick.application.stats.AgentStats
import com.github.uncomplexco.sidekick.application.stats.AgentUsageStats
import com.github.uncomplexco.sidekick.application.turn.DeterministicParticipationClassifier
import com.github.uncomplexco.sidekick.application.turn.ResponseDelivery
import com.github.uncomplexco.sidekick.application.turn.TurnContext
import com.github.uncomplexco.sidekick.application.turn.TurnCoordinator
import com.github.uncomplexco.sidekick.application.turn.TurnFactory
import com.github.uncomplexco.sidekick.application.turn.TurnParticipation
import com.github.uncomplexco.sidekick.ports.AutomationRunsRepository
import com.github.uncomplexco.sidekick.testing.AutomationFixture
import com.github.uncomplexco.sidekick.testing.CommittedAutomationRun
import com.github.uncomplexco.sidekick.testing.StubChatAdapter
import com.github.uncomplexco.sidekick.testing.StubSkillsCatalog
import com.github.uncomplexco.sidekick.testing.StubTurnFactory
import com.github.uncomplexco.sidekick.testing.automationFixture
import com.github.uncomplexco.sidekick.testing.virtualPathsFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.mock

class RunAutomationUsecaseTest {
    @TempDir lateinit var dir: Path

    @Test
    fun `each firing runs headless in a fresh session and finishes after execution`() =
        runBlocking {
            val fixture = automationFixture(dir)
            val first = createAndClaim(fixture)
            val second = fixture.service.claimDueRuns(SECOND_CLAIM).single()
            val store = FilesystemConversationStateStore(fixture.config, ChatPlatform.SLACK)
            val chat = StubChatAdapter()
            val contexts = mutableListOf<TurnContext>()
            val inputs = mutableListOf<List<SessionMessage>>()
            val sessionsAtExecution = mutableListOf<List<Session>>()
            val runsAtExecution = mutableListOf<CommittedAutomationRun>()
            val usecase =
                usecase(
                    fixture,
                    turnFactory = chat.turnFactory,
                    store = store,
                ) { context, input, _, _ ->
                    contexts += context
                    inputs += input
                    sessionsAtExecution += fixture.committedSessions()
                    runsAtExecution += fixture.committedAutomationRuns().last()
                    completedTurn()
                }

            val beforeDispatch = Instant.now()
            usecase.run(first)
            val firstFinished = fixture.committedAutomationRuns().single()
            usecase.run(second)
            val afterDispatch = Instant.now()

            val sessions = fixture.committedSessions()
            val runs = fixture.committedAutomationRuns()
            val conversations =
                listOf(FIRST_CONVERSATION, ConversationId("C123", "automation_1_1704070800000"))
            assertEquals(conversations.map { it.lockKey() }, sessions.map { it.uid })
            assertEquals(conversations, contexts.map { it.conversation.conversationId })
            assertEquals(listOf(sessions.take(1), sessions), sessionsAtExecution)
            assertEquals(
                listOf(fixture.projectId, fixture.projectId),
                sessions.map { it.projectId },
            )
            assertTrue(sessions.all { it.startedAt in beforeDispatch..afterDispatch })
            assertEquals(sessions.map { it.id }, runs.map { it.sessionId })
            assertEquals(sessions.map { it.startedAt }, runs.map { it.startedAt })
            assertEquals(List(2) { first.automation.id }, runs.map { it.automationId })
            assertEquals(runs.map { it.copy(finishedAt = null) }, runsAtExecution)
            assertEquals(firstFinished, runs.first())
            runs.forEach {
                assertTrue(requireNotNull(it.finishedAt) in it.startedAt..afterDispatch)
            }

            val claims = listOf(FIRST_CLAIM, SECOND_CLAIM)
            contexts.forEachIndexed { index, context ->
                val conversation = conversations[index]
                val messages = store.load(conversation).messages
                val request = messages.single { it.role == SessionMessageRole.USER }
                val reply = messages.single { it.role == SessionMessageRole.ASSISTANT }
                val input = inputs[index].single()
                assertEquals(conversation.threadId, request.id)
                assertEquals(claims[index].toEpochMilli(), request.createdAtMs)
                assertEquals(MessageAuthor("automation-1", "Report"), request.author)
                assertEquals("Run the report", input.text)
                assertEquals(input.text, request.text)
                assertEquals(request.id, input.id)
                assertEquals(true, request.replied)
                assertEquals("done", reply.text)
                assertTrue(context.conversation.history.messages.isEmpty())
                assertTrue(context.headless)
                assertNull(context.chatSource)
            }
            assertEquals(listOf("done", "done"), chat.replies)
            assertTrue(chat.openedEvents.isEmpty())
            assertTrue(chat.historyRequests.isEmpty())
            assertTrue(chat.lifecycleEvents.isEmpty())
        }

    @Test
    fun `invalid project configuration reports failure and finishes without recording messages`() =
        runBlocking {
            val fixture = automationFixture(dir)
            val run = createAndClaim(fixture)
            val store = FilesystemConversationStateStore(fixture.config, ChatPlatform.SLACK)
            val paths =
                virtualPathsFactory(fixture.config, ChatPlatform.SLACK)
                    .forConversation(FIRST_CONVERSATION)
            Files.writeString(
                paths.projectRoot.resolve("AGENTS.md"),
                "---\ntags: engineering\n---\nInstructions",
            )
            val chat = StubChatAdapter()
            val usecase = usecase(fixture, turnFactory = chat.turnFactory, store = store)

            usecase.run(run)

            assertContains(chat.replies.single(), "Invalid project configuration in AGENTS.md")
            assertFalse(store.exists(FIRST_CONVERSATION))
            val persisted = fixture.committedAutomationRuns().single()
            assertTrue(requireNotNull(persisted.finishedAt) in persisted.startedAt..Instant.now())
        }

    @Test
    fun `a delivery failure finishes the run and propagates unchanged`() = runBlocking {
        val fixture = automationFixture(dir)
        val run = createAndClaim(fixture)
        val failure = IllegalStateException("Could not deliver reply")
        val usecase =
            usecase(fixture, turnFactory = failingDelivery(failure)) { _, _, _, _ ->
                completedTurn()
            }

        val thrown = assertFailsWith<IllegalStateException> { usecase.run(run) }

        assertSame(failure, thrown)
        val persisted = fixture.committedAutomationRuns().single()
        assertTrue(requireNotNull(persisted.finishedAt) in persisted.startedAt..Instant.now())
    }

    @Test
    fun `failure opening automation output finishes the committed run and propagates unchanged`() =
        runBlocking {
            val fixture = automationFixture(dir)
            val run = createAndClaim(fixture)
            val failure = IllegalStateException("Could not open automation output")
            var runAtOutputCreation: CommittedAutomationRun? = null
            val turnFactory =
                mock(TurnFactory::class.java) {
                    runAtOutputCreation = fixture.committedAutomationRuns().single()
                    throw failure
                }
            val usecase = usecase(fixture, turnFactory = turnFactory)

            val thrown = assertFailsWith<IllegalStateException> { usecase.run(run) }

            assertSame(failure, thrown)
            val persisted = fixture.committedAutomationRuns().single()
            assertEquals(persisted.copy(finishedAt = null), runAtOutputCreation)
            assertTrue(requireNotNull(persisted.finishedAt) in persisted.startedAt..Instant.now())
        }

    @Test
    fun `cancelling the dispatch finishes the run before propagating cancellation`() = runBlocking {
        val fixture = automationFixture(dir)
        val run = createAndClaim(fixture)
        val cancellation = CancellationException("Dispatch cancelled")
        var thrown: CancellationException? = null
        var runWhenCancellationPropagates: CommittedAutomationRun? = null
        val usecase =
            usecase(fixture) { _, _, _, _ ->
                currentCoroutineContext().cancel(cancellation)
                throw cancellation
            }

        launch {
                try {
                    usecase.run(run)
                } catch (error: CancellationException) {
                    runWhenCancellationPropagates = fixture.committedAutomationRuns().single()
                    thrown = error
                    throw error
                }
            }
            .join()

        assertSame(cancellation, thrown)
        val persisted = fixture.committedAutomationRuns().single()
        assertEquals(persisted, runWhenCancellationPropagates)
        assertTrue(requireNotNull(persisted.finishedAt) in persisted.startedAt..Instant.now())
    }

    @Test
    fun `a run insert failure rolls back the session and skips the turn`() = runBlocking {
        val fixture = automationFixture(dir)
        val run = createAndClaim(fixture)
        val failure = IllegalStateException("Could not insert run")
        val automationRuns = mock(AutomationRunsRepository::class.java) { throw failure }

        val thrown =
            assertFailsWith<IllegalStateException> {
                usecase(fixture, automationRuns = automationRuns).run(run)
            }

        assertEquals(failure.message, thrown.message)
        assertEquals(emptyList(), fixture.committedSessions())
        assertEquals(emptyList(), fixture.committedAutomationRuns())
    }

    @Test
    fun `a finish write failure does not replace the turn failure`() = runBlocking {
        val fixture = automationFixture(dir)
        val run = createAndClaim(fixture)
        val turnFailure = IllegalStateException("Could not deliver reply")
        val finishFailure = IllegalStateException("Could not finish run")
        val automationRuns =
            object : AutomationRunsRepository by fixture.automationRuns {
                override fun finish(id: Long, finishedAt: Instant) {
                    throw finishFailure
                }
            }
        val usecase =
            usecase(fixture, automationRuns, failingDelivery(turnFailure)) { _, _, _, _ ->
                completedTurn()
            }

        val thrown = assertFailsWith<IllegalStateException> { usecase.run(run) }

        assertSame(turnFailure, thrown)
        val suppressed = assertIs<IllegalStateException>(thrown.suppressed.single())
        assertEquals(finishFailure.message, suppressed.message)
        assertNull(fixture.committedAutomationRuns().single().finishedAt)
    }

    @Test
    fun `deleting an automation during its turn still allows its run to finish`() = runBlocking {
        val fixture = automationFixture(dir)
        val run = createAndClaim(fixture)
        val usecase =
            usecase(fixture) { _, _, _, _ ->
                fixture.service.delete(run.project.uid, run.automation.uid)
                completedTurn()
            }

        usecase.run(run)

        assertEquals(emptyList(), fixture.service.list(run.project.uid))
        val persisted = fixture.committedAutomationRuns().single()
        assertEquals(run.automation.id, persisted.automationId)
        assertTrue(requireNotNull(persisted.finishedAt) in persisted.startedAt..Instant.now())
    }

    private fun createAndClaim(fixture: AutomationFixture): AutomationRun {
        fixture.service.create(
            "C123",
            CreateAutomation(
                "Report",
                null,
                "Run the report",
                scheduledTrigger("* * * * *", "UTC"),
            ),
        )
        return fixture.service.claimDueRuns(FIRST_CLAIM).single()
    }

    private fun usecase(
        fixture: AutomationFixture,
        automationRuns: AutomationRunsRepository = fixture.automationRuns,
        turnFactory: TurnFactory = StubChatAdapter().turnFactory,
        store: FilesystemConversationStateStore =
            FilesystemConversationStateStore(fixture.config, ChatPlatform.SLACK),
        agent: AgentTurnExecutor = AgentTurnExecutor { _, _, _, _ ->
            throw AssertionError("Unexpected turn")
        },
    ): RunAutomationUsecase {
        val sessionManager =
            SessionManager(
                store,
                virtualPathsFactory(fixture.config, ChatPlatform.SLACK),
                SessionContextCompactor { _, _, _ -> error("No compaction expected") },
                ProjectContexts(),
            )
        val skills = StubSkillsCatalog()
        val participation =
            TurnParticipation(fixture.config, DeterministicParticipationClassifier()) {
                error("No classification expected")
            }
        val coordinator = TurnCoordinator(sessionManager, participation, agent, skills, turnFactory)
        return RunAutomationUsecase(
            coordinator,
            fixture.sessions,
            automationRuns,
            fixture.transactions,
            turnFactory,
            sessionManager,
            skills,
        )
    }

    private fun failingDelivery(failure: IllegalStateException): TurnFactory {
        val delivery = mock(ResponseDelivery::class.java) { throw failure }
        return StubTurnFactory(StubChatAdapter().output.copy(delivery = delivery))
    }

    private fun completedTurn() =
        TurnExecutionResult.Completed(
            AgentResponse("done"),
            AgentStats("normal", AgentUsageStats()),
        )

    private companion object {
        val FIRST_CLAIM: Instant = Instant.parse("2024-01-01T00:00:00Z")
        val SECOND_CLAIM: Instant = Instant.parse("2024-01-01T01:00:00Z")
        val FIRST_CONVERSATION = ConversationId("C123", "automation_1_1704067200000")
    }
}
