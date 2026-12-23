package com.github.uncomplexco.sidekick.adapters.spring

import com.github.uncomplexco.sidekick.application.core.AutomationRun
import com.github.uncomplexco.sidekick.application.core.CreateAutomation
import com.github.uncomplexco.sidekick.application.core.scheduledTrigger
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.ports.AutomationDispatcher
import com.github.uncomplexco.sidekick.testing.AutomationFixture
import com.github.uncomplexco.sidekick.testing.automationFixture
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.support.StaticListableBeanFactory

class AutomationsSchedulerTest {
    @TempDir lateinit var dir: Path

    @Test
    fun `claims and dispatches a SQLite automation due in current minute`() {
        // Arrange
        val fixture = automationFixture(dir)
        val created =
            fixture.service.create(
                "C123",
                CreateAutomation("hourly", null, "report", scheduledTrigger("* * * * *", "UTC")),
            )
        val dispatched = mutableListOf<AutomationRun>()
        val dispatcher = AutomationDispatcher { dispatched.add(it) }
        val provider =
            StaticListableBeanFactory(mapOf("dispatcher" to dispatcher))
                .getBeanProvider(AutomationDispatcher::class.java)
        val scheduler =
            AutomationsScheduler(
                fixture.service,
                provider,
                SidekickCoroutineScope(CoroutineScope(Dispatchers.Unconfined)),
            )

        // Act
        scheduler.tick()

        // Assert
        val stored = AutomationFixture(fixture.config).repository.load(fixture.projectId).single()
        assertEquals(fixture.projectId, dispatched.single().project.id)
        assertEquals(stored, dispatched.single().automation)
        assertEquals(created.id, stored.id)
        assertNotNull(stored.lastRunAt)
    }
}
