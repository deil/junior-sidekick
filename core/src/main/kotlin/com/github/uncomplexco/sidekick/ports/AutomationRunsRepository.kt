package com.github.uncomplexco.sidekick.ports

import java.time.Instant

interface AutomationRunsRepository {
    fun insert(automationId: Long, sessionId: Long, startedAt: Instant): Long

    fun finish(id: Long, finishedAt: Instant)
}
