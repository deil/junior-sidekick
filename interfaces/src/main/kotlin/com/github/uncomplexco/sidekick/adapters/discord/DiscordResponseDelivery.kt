package com.github.uncomplexco.sidekick.adapters.discord

import com.github.uncomplexco.sidekick.adapters.chat.ChatUiRenderer
import com.github.uncomplexco.sidekick.adapters.statusLine
import com.github.uncomplexco.sidekick.application.agent.AgentResponse
import com.github.uncomplexco.sidekick.application.chat.PublishedMessage
import com.github.uncomplexco.sidekick.application.context.SystemPromptBuilder
import com.github.uncomplexco.sidekick.application.turn.ReplyAttachment
import com.github.uncomplexco.sidekick.application.turn.ResponseDelivery
import com.github.uncomplexco.sidekick.application.turn.ResponseMetadata
import java.io.IOException
import kotlin.time.Clock
import kotlinx.serialization.json.JsonObject
import net.dv8tion.jda.api.exceptions.ErrorResponseException
import org.slf4j.LoggerFactory

internal class DiscordResponseDelivery(
    private val upload: suspend (ReplyAttachment) -> DiscordSentMessage = {
        error("File upload is not configured")
    },
    private val renderer: ChatUiRenderer = ChatUiRenderer(),
    private val sendCard: suspend (JsonObject) -> DiscordSentMessage = {
        error("Card delivery is not configured")
    },
    private val send: suspend (String) -> DiscordSentMessage,
) : ResponseDelivery {
    override suspend fun deliver(
        response: AgentResponse,
        metadata: ResponseMetadata,
    ): PublishedMessage {
        val uploaded =
            response.attachments.mapNotNull { attachment ->
                try {
                    log.info("Uploading Discord reply attachment name={}", attachment.name)
                    upload(attachment)
                } catch (error: IOException) {
                    log.warn(
                        "Discord reply attachment upload failed for {}",
                        attachment.name,
                        error,
                    )
                    null
                } catch (error: ErrorResponseException) {
                    log.warn(
                        "Discord reply attachment upload failed for {}",
                        attachment.name,
                        error,
                    )
                    null
                }
            }
        val replyText =
            response.text.takeUnless {
                it.isBlank() || it.contains(SystemPromptBuilder.NO_REPLY_MARKER)
            }
        val text = replyText.orEmpty()

        if (text.isBlank()) {
            val timestamp = Clock.System.now().toEpochMilliseconds()
            return uploaded.lastOrNull()?.let { PublishedMessage(it.id, it.createdAtMs) }
                ?: PublishedMessage("no_reply:$timestamp", timestamp)
        }

        val statusSubtext =
            metadata
                .statusLine()
                ?.takeIf { it.isNotBlank() }
                ?.lineSequence()
                ?.joinToString(prefix = "\n\n", separator = "\n") { "-# $it" }
                .orEmpty()
        val parts = renderer.render("discord", text)
        var sent: DiscordSentMessage? = null
        parts.forEachIndexed { index, part ->
            if (part.payload != null) {
                log.info("Posting rendered Discord card")
                sent = sendCard(part.payload)
            } else {
                val content =
                    part.text.orEmpty() + if (index == parts.lastIndex) statusSubtext else ""
                if (content.isNotBlank()) {
                    splitDiscordMessage(content).forEach { sent = send(it) }
                }
            }
        }
        if (parts.lastOrNull()?.payload != null && statusSubtext.isNotBlank()) {
            splitDiscordMessage(statusSubtext).forEach { sent = send(it) }
        }
        val last = checkNotNull(sent)
        return PublishedMessage(last.id, last.createdAtMs)
    }

    private companion object {
        val log = LoggerFactory.getLogger(DiscordResponseDelivery::class.java)
    }
}
