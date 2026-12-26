package com.github.uncomplexco.sidekick.application.chat

sealed interface SteeringInput {
    data class Messages(val events: List<ChatMessageEvent>) : SteeringInput

    data object StopRequested : SteeringInput
}

fun interface SteeringInbox {
    suspend fun drain(): SteeringInput

    fun stopRequested(): Boolean = false
}
