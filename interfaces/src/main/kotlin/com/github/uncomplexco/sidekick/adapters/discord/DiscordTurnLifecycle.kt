package com.github.uncomplexco.sidekick.adapters.discord

import com.github.uncomplexco.sidekick.application.chat.ChatMessageEvent
import com.github.uncomplexco.sidekick.application.chat.TurnLifecycle
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import org.slf4j.LoggerFactory

internal class DiscordTurnLifecycle(
    scope: SidekickCoroutineScope,
    private val updateReaction: suspend (ChatMessageEvent, String, Boolean) -> Unit = { _, _, _ ->
    },
    private val startTyping: () -> AutoCloseable = { AutoCloseable {} },
    edit: suspend (String, String) -> Unit = { _, _ -> error("Message editing is not configured") },
    send: suspend (String) -> DiscordSentMessage,
) : TurnLifecycle {
    private var turnActive = false
    private var typingHeartbeat: AutoCloseable? = null
    private val messages = DiscordProgressMessages(scope, send, edit)

    override suspend fun begin() {
        turnActive = true
        messages.begin()
    }

    override fun progress(text: String?) {
        if (turnActive && typingHeartbeat == null) {
            typingHeartbeat = startTyping()
        }
    }

    override suspend fun end() {
        turnActive = false
        messages.end()
        typingHeartbeat?.close()
        typingHeartbeat = null
    }

    override suspend fun markProcessing(event: ChatMessageEvent) {
        updateReaction(event, PROCESSING_REACTION, add = true)
    }

    override suspend fun reportStatus(text: String, key: String, refresh: (() -> String)?) {
        messages.report(text, key, refresh)
    }

    override suspend fun markCompleted(event: ChatMessageEvent) {
        updateReaction(event, PROCESSING_REACTION, add = false)
        updateReaction(event, COMPLETED_REACTION, add = true)
    }

    override suspend fun markFailed(event: ChatMessageEvent) {
        updateReaction(event, PROCESSING_REACTION, add = false)
    }

    private suspend fun updateReaction(
        event: ChatMessageEvent,
        emoji: String,
        add: Boolean,
    ) {
        runCatching { updateReaction.invoke(event, emoji, add) }
            .onFailure { log.warn("Discord processing reaction update failed", it) }
    }

    private companion object {
        const val PROCESSING_REACTION = "👀"
        const val COMPLETED_REACTION = "✅"
        val log = LoggerFactory.getLogger(DiscordTurnLifecycle::class.java)
    }
}
