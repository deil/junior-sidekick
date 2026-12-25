package com.github.uncomplexco.sidekick.adapters.slack

import com.github.uncomplexco.sidekick.application.chat.ChatDestination
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.slack.api.methods.request.agents.sessions.AgentsSessionsSetStatusRequest
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SlackTurnOutputActivityTest {
    @Test
    fun `begin alone is invisible and missing thread never publishes`() = runTest {
        // Arrange
        val api = SlackActivityApi { testScheduler.currentTime }
        val scope = SidekickCoroutineScope(backgroundScope)
        val slack = slackPlatformForOutputTests(api.client, scope)
        val output = SlackTurnOutput(slack, ChatDestination.Thread(CHANNEL, THREAD))
        val withoutThread = SlackTurnOutput(slack, ChatDestination.Channel(CHANNEL))

        // Act
        output.begin()
        withoutThread.begin()
        withoutThread.progress("Working")
        runCurrent()
        advanceTimeBy(121_000)
        runCurrent()
        withoutThread.end()

        // Assert
        assertTrue(api.calls.isEmpty())
    }

    @Test
    fun `repeated progress keeps processing without resetting or duplicating renewal`() = runTest {
        // Arrange
        val api = SlackActivityApi { testScheduler.currentTime }
        val output =
            slackTurnOutput(
                api.client,
                ChatDestination.Thread(CHANNEL, THREAD),
                SidekickCoroutineScope(backgroundScope),
            )
        output.begin()
        output.progress()
        runCurrent()

        // Act
        advanceTimeBy(2_000)
        output.progress("Compacting conversation...")
        advanceTimeBy(5_999)
        runCurrent()
        assertEquals(listOf(0L, 2_000L), api.calls.map { it.time })
        advanceTimeBy(1)
        runCurrent()
        advanceTimeBy(8_000)
        runCurrent()
        output.progress()
        advanceTimeBy(8_000)
        runCurrent()

        // Assert
        assertEquals(
            listOf(0L, 2_000L, 8_000L, 16_000L, 16_000L, 24_000L),
            api.calls.map { it.time },
        )
        assertTrue(api.calls.all { it.request.status == "processing" })
    }

    @Test
    fun `rejected renewal does not prevent the next processing update`() = assertRenewalRecovers {
        false
    }

    @Test
    fun `throwing renewal does not prevent the next processing update`() = assertRenewalRecovers {
        throw IOException("Temporary failure")
    }

    private fun assertRenewalRecovers(failRenewal: (AgentsSessionsSetStatusRequest) -> Boolean) =
        runTest {
            val api = SlackActivityApi { testScheduler.currentTime }
            val output =
                slackTurnOutput(
                    api.client,
                    ChatDestination.Thread(CHANNEL, THREAD),
                    SidekickCoroutineScope(backgroundScope),
                )
            output.begin()
            output.progress("Still working")
            runCurrent()

            api.beforeStatus = failRenewal
            advanceTimeBy(8_000)
            runCurrent()
            api.beforeStatus = { true }
            advanceTimeBy(8_000)
            runCurrent()

            assertEquals(listOf(0L, 8_000L, 16_000L), api.calls.map { it.time })
            assertEquals(
                listOf(0L to "processing", 16_000L to "processing"),
                api.appliedStatuses.map { it.time to it.request.status },
            )
            assertEquals("processing", api.visibleStatus(CHANNEL, THREAD))
        }

    @Test
    fun `end rejects late progress and a new turn starts processing again`() = runTest {
        // Arrange
        val api = SlackActivityApi { testScheduler.currentTime }
        val output =
            slackTurnOutput(
                api.client,
                ChatDestination.Thread(CHANNEL, THREAD),
                SidekickCoroutineScope(backgroundScope),
            )
        output.begin()
        output.progress("Old work")
        runCurrent()

        // Act
        output.end()
        output.progress("Too late")
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(listOf("processing", "active"), api.calls.map { it.request.status })
        output.begin()
        output.progress()
        runCurrent()
        advanceTimeBy(8_000)
        runCurrent()

        // Assert
        assertEquals(listOf(0L, 0L, 60_000L, 68_000L), api.calls.map { it.time })
        assertEquals("processing", api.calls.last().request.status)
    }

    @Test
    fun `pending cleanup from previous turn cannot clear the next turn activity`() = runTest {
        // Arrange
        val api = SlackActivityApi { testScheduler.currentTime }
        val output =
            slackTurnOutput(
                api.client,
                ChatDestination.Thread(CHANNEL, THREAD),
                SidekickCoroutineScope(backgroundScope),
            )
        output.begin()
        output.progress("Old work")
        runCurrent()

        // Act
        output.end()
        output.begin()
        output.progress("New work")
        runCurrent()
        advanceTimeBy(8_000)
        runCurrent()

        // Assert
        assertEquals("processing", api.visibleStatus(CHANNEL, THREAD))
        assertEquals(
            listOf("processing", "active", "processing", "processing"),
            api.calls.map { it.request.status },
        )
    }

    @Test
    fun `scope shutdown clears active status and cannot resurrect it`() = runTest {
        // Arrange
        val api = SlackActivityApi { testScheduler.currentTime }
        val scope = SidekickCoroutineScope(backgroundScope)
        val output = slackTurnOutput(api.client, ChatDestination.Thread(CHANNEL, THREAD), scope)
        output.begin()
        output.progress()
        runCurrent()

        // Act
        scope.close()
        runCurrent()
        output.progress("Too late")
        output.begin()
        output.progress("Cancelled scope")
        runCurrent()
        advanceTimeBy(60_000)
        runCurrent()

        // Assert
        assertNull(api.visibleStatus(CHANNEL, THREAD))
        assertEquals(1, api.calls.count { it.request.status == "processing" })
        assertEquals("active", api.calls.last().request.status)
    }

    @Test
    fun `already cancelled scope never publishes activity`() = runTest {
        // Arrange
        val api = SlackActivityApi { testScheduler.currentTime }
        val scope = SidekickCoroutineScope(backgroundScope)
        scope.close()
        val output = slackTurnOutput(api.client, ChatDestination.Thread(CHANNEL, THREAD), scope)

        // Act
        output.begin()
        output.progress()
        runCurrent()
        advanceTimeBy(60_000)
        runCurrent()

        // Assert
        assertNull(api.visibleStatus(CHANNEL, THREAD))
        assertTrue(api.calls.all { it.request.status == "active" })
    }

    @Test
    fun `end clears after an in-flight renewal and old work cannot affect next turn`() = runTest {
        // Arrange
        val api = SlackActivityApi { testScheduler.currentTime }
        val output =
            slackTurnOutput(
                api.client,
                ChatDestination.Thread(CHANNEL, THREAD),
                SidekickCoroutineScope(backgroundScope),
            )
        val refreshing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val endStarted = CountDownLatch(1)
        output.begin()
        output.progress("Old work")
        runCurrent()
        api.beforeStatus = {
            api.beforeStatus = { true }
            refreshing.countDown()
            check(release.await(5, TimeUnit.SECONDS)) { "Renewal release timed out" }
            true
        }

        // Act
        Executors.newFixedThreadPool(2).use { workers ->
            val refresh = workers.submit {
                testScheduler.advanceTimeBy(8_000)
                testScheduler.runCurrent()
            }
            try {
                assertTrue(refreshing.await(5, TimeUnit.SECONDS))
                val end = workers.submit {
                    endStarted.countDown()
                    output.end()
                }
                assertTrue(endStarted.await(5, TimeUnit.SECONDS))
                release.countDown()
                refresh.get(5, TimeUnit.SECONDS)
                end.get(5, TimeUnit.SECONDS)
            } finally {
                release.countDown()
            }
        }
        assertNull(api.visibleStatus(CHANNEL, THREAD))
        output.begin()
        output.progress("New work")
        runCurrent()
        advanceTimeBy(16_000)
        runCurrent()

        // Assert
        assertEquals(
            listOf("processing", "processing", "active", "processing", "processing", "processing"),
            api.appliedStatuses.map { it.request.status },
        )
    }

    companion object {
        private const val CHANNEL = "D123"
        private const val THREAD = "1700000000.000"
    }
}
