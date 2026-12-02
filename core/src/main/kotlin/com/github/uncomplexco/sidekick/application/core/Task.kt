package com.github.uncomplexco.sidekick.application.core

import java.time.Instant

data class Task(
    val id: Long,
    val uid: String,
    val sessionId: Long,
    val parentSessionId: Long?,
    val description: String,
    val subagentType: String,
    val prompt: String,
    val startedAt: Instant,
)
