package com.github.uncomplexco.sidekick.application.core

import com.github.uncomplexco.sidekick.ports.SessionsRepository
import com.github.uncomplexco.sidekick.ports.TasksRepository
import com.github.uncomplexco.sidekick.ports.TransactionRunner
import java.time.Instant
import org.springframework.stereotype.Component

@Component
class TaskRecorder(
    private val sessions: SessionsRepository,
    private val tasks: TasksRepository,
    private val transactions: TransactionRunner,
) {
    suspend fun record(
        uid: String,
        sessionUid: String,
        projectId: Long?,
        description: String,
        subagentType: String,
        prompt: String,
        startedAt: Instant,
    ): Task = transactions.inTransaction {
        val session = sessions.insert(sessionUid, projectId, startedAt)
        tasks.insert(uid, session.id, null, description, subagentType, prompt, startedAt)
    }
}
