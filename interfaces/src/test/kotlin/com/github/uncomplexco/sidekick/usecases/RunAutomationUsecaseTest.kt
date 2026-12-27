package com.github.uncomplexco.sidekick.usecases

import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.core.AutomationRun
import com.github.uncomplexco.sidekick.application.core.CreateAutomation
import com.github.uncomplexco.sidekick.application.core.Session
import com.github.uncomplexco.sidekick.application.core.scheduledTrigger
import com.github.uncomplexco.sidekick.application.turn.TurnCoordinator
import com.github.uncomplexco.sidekick.application.turn.TurnFactory
import com.github.uncomplexco.sidekick.ports.AutomationRunsRepository
import com.github.uncomplexco.sidekick.testing.AutomationFixture
import com.github.uncomplexco.sidekick.testing.CommittedAutomationRun
import com.github.uncomplexco.sidekick.testing.StubChatAdapter
import com.github.uncomplexco.sidekick.testing.automationFixture
import java.nio.file.Path
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.mock

class RunAutomationUsecaseTest {
    @TempDir lateinit var dir: Path

    @Test
    fun `each firing commits a fresh session and unfinished run before handoff and finishes on return`() =
        runBlocking {
            val fixture = automationFixture(dir)
            val first = createAndClaim(fixture)
            val second = fixture.service.claimDueRuns(SECOND_CLAIM).single()
            val handedOffConversations = mutableListOf<ConversationId>()
            val handedOffClaimTimes = mutableListOf<Long>()
            val sessionsAtHandoff = mutableListOf<List<Session>>()
            val runsAtHandoff = mutableListOf<CommittedAutomationRun>()
            val coordinator =
                mock(TurnCoordinator::class.java) { invocation ->
                    handedOffConversations += invocation.getArgument<ConversationId>(0)
                    handedOffClaimTimes += invocation.getArgument<Long>(3)
                    sessionsAtHandoff += fixture.committedSessions()
                    runsAtHandoff += fixture.committedAutomationRuns().last()
                    null
                }
            val usecase = usecase(fixture, coordinator)

            val beforeDispatch = Instant.now()
            usecase.run(first)
            val firstFinished = fixture.committedAutomationRuns().single()
            usecase.run(second)
            val afterDispatch = Instant.now()

            val sessions = fixture.committedSessions()
            val runs = fixture.committedAutomationRuns()
            val uid = first.automation.uid
            assertEquals(
                listOf(
                    "C123:automation_${uid}_1704067200000",
                    "C123:automation_${uid}_1704070800000",
                ),
                sessions.map { it.uid },
            )
            assertEquals(sessions.map { it.uid }, handedOffConversations.map { it.lockKey() })
            assertEquals(
                listOf(FIRST_CLAIM.toEpochMilli(), SECOND_CLAIM.toEpochMilli()),
                handedOffClaimTimes,
            )
            assertEquals(listOf(sessions.take(1), sessions), sessionsAtHandoff)
            assertEquals(
                listOf(fixture.projectId, fixture.projectId),
                sessions.map { it.projectId },
            )
            assertTrue(sessions.all { it.startedAt in beforeDispatch..afterDispatch })
            assertEquals(sessions.map { it.id }, runs.map { it.sessionId })
            assertEquals(sessions.map { it.startedAt }, runs.map { it.startedAt })
            assertEquals(List(2) { first.automation.id }, runs.map { it.automationId })
            assertEquals(runs.map { it.copy(finishedAt = null) }, runsAtHandoff)
            assertEquals(firstFinished, runs.first())
            runs.forEach {
                assertTrue(requireNotNull(it.finishedAt) in it.startedAt..afterDispatch)
            }
        }

    @Test
    fun `a thrown turn failure finishes the run and propagates unchanged`() = runBlocking {
        val fixture = automationFixture(dir)
        val run = createAndClaim(fixture)
        val failure = IllegalStateException("Turn failed")
        val coordinator = mock(TurnCoordinator::class.java) { throw failure }

        val thrown =
            assertFailsWith<IllegalStateException> { usecase(fixture, coordinator).run(run) }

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
            val coordinator = mock(TurnCoordinator::class.java) { error("Unexpected turn") }
            val usecase = usecase(fixture, coordinator, turnFactory = turnFactory)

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
        lateinit var dispatch: Job
        val coordinator =
            mock(TurnCoordinator::class.java) {
                dispatch.cancel(cancellation)
                throw cancellation
            }
        val usecase = usecase(fixture, coordinator)
        dispatch =
            launch(start = CoroutineStart.LAZY) {
                try {
                    usecase.run(run)
                } catch (error: CancellationException) {
                    thrown = error
                    throw error
                }
            }

        dispatch.join()

        assertSame(cancellation, thrown)
        val persisted = fixture.committedAutomationRuns().single()
        assertTrue(requireNotNull(persisted.finishedAt) in persisted.startedAt..Instant.now())
    }

    @Test
    fun `a run insert failure rolls back the session and skips the turn`() = runBlocking {
        val fixture = automationFixture(dir)
        val run = createAndClaim(fixture)
        val failure = IllegalStateException("Could not insert run")
        val automationRuns = mock(AutomationRunsRepository::class.java) { throw failure }
        val coordinator = mock(TurnCoordinator::class.java) { error("Unexpected turn") }

        val thrown =
            assertFailsWith<IllegalStateException> {
                usecase(fixture, coordinator, automationRuns).run(run)
            }

        assertEquals(failure.message, thrown.message)
        assertEquals(emptyList(), fixture.committedSessions())
        assertEquals(emptyList(), fixture.committedAutomationRuns())
    }

    @Test
    fun `a finish write failure does not replace the turn failure`() = runBlocking {
        val fixture = automationFixture(dir)
        val run = createAndClaim(fixture)
        val turnFailure = IllegalStateException("Turn failed")
        val finishFailure = IllegalStateException("Could not finish run")
        val automationRuns =
            object : AutomationRunsRepository by fixture.automationRuns {
                override fun finish(id: Long, finishedAt: Instant) {
                    throw finishFailure
                }
            }
        val coordinator = mock(TurnCoordinator::class.java) { throw turnFailure }

        val thrown =
            assertFailsWith<IllegalStateException> {
                usecase(fixture, coordinator, automationRuns).run(run)
            }

        assertSame(turnFailure, thrown)
        val suppressed = assertIs<IllegalStateException>(thrown.suppressed.single())
        assertEquals(finishFailure.message, suppressed.message)
        assertNull(fixture.committedAutomationRuns().single().finishedAt)
    }

    @Test
    fun `deleting an automation during its turn still allows its run to finish`() = runBlocking {
        val fixture = automationFixture(dir)
        val run = createAndClaim(fixture)
        val coordinator =
            mock(TurnCoordinator::class.java) {
                fixture.service.delete(run.project.uid, run.automation.uid)
                null
            }

        usecase(fixture, coordinator).run(run)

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
        coordinator: TurnCoordinator,
        automationRuns: AutomationRunsRepository = fixture.automationRuns,
        turnFactory: TurnFactory = StubChatAdapter().turnFactory,
    ) =
        RunAutomationUsecase(
            coordinator,
            fixture.sessions,
            automationRuns,
            fixture.transactions,
            turnFactory,
        )

    private companion object {
        val FIRST_CLAIM: Instant = Instant.parse("2024-01-01T00:00:00Z")
        val SECOND_CLAIM: Instant = Instant.parse("2024-01-01T01:00:00Z")
    }
}
