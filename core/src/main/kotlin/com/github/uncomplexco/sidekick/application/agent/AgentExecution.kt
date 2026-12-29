package com.github.uncomplexco.sidekick.application.agent

import com.github.uncomplexco.sidekick.application.conversation.SessionMessage
import com.github.uncomplexco.sidekick.application.stats.AgentStats
import com.github.uncomplexco.sidekick.application.turn.ReplyAttachment
import java.nio.file.Files
import kotlin.collections.forEach

sealed interface TurnExecutionResult {
    val stats: AgentStats

    data class Completed(val response: AgentResponse, override val stats: AgentStats) :
        TurnExecutionResult

    data class Stopped(override val stats: AgentStats) : TurnExecutionResult
}

fun interface AgentInbox {
    /** Returns only new messages, after refreshing the shared turn context's live fields. */
    suspend fun drain(): List<SessionMessage>

    fun stopRequested(): Boolean = false
}

data class AgentResponse(
    val text: String,
    val attachments: List<ReplyAttachment> = emptyList(),
) {
    fun deleteAttachments() {
        attachments.forEach { Files.deleteIfExists(it.path) }
    }
}
