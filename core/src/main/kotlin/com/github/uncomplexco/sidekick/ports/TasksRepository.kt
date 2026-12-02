package com.github.uncomplexco.sidekick.ports

import com.github.uncomplexco.sidekick.application.core.Task
import java.time.Instant

interface TasksRepository {
    fun insert(
        uid: String,
        sessionId: Long,
        parentSessionId: Long?,
        description: String,
        subagentType: String,
        prompt: String,
        startedAt: Instant,
    ): Task
}
