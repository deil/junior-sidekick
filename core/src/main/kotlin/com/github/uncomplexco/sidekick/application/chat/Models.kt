package com.github.uncomplexco.sidekick.application.chat

import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import kotlinx.serialization.Serializable

@Serializable
data class ChatMessageEvent(
    val channelId: String,
    val threadId: String?,
    val message: IncomingMessage,
) {
    companion object {
        const val INBOX_TYPE = "chat:Message"
    }
}

@Serializable
data class IncomingChatFile(
    val id: String,
    val name: String,
    val mimetype: String?,
    val filetype: String?,
    val urlPrivateDownload: String,
    val permalink: String,
    val localPath: String?,
    val summary: String? = null,
)

@Serializable
data class IncomingMessage(
    val id: String,
    val createdAtMs: Long,
    val sender: MessageAuthor,
    val text: String,
    val type: IncomingMessageType,
    val files: List<IncomingChatFile> = emptyList(),
)
