package com.github.uncomplexco.sidekick.testing

import com.github.uncomplexco.sidekick.application.agent.AgentResponse
import com.github.uncomplexco.sidekick.application.chat.ChannelVisibility
import com.github.uncomplexco.sidekick.application.chat.ChatChannelDetails
import com.github.uncomplexco.sidekick.application.chat.ChatMessage
import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.chat.ChatTurn
import com.github.uncomplexco.sidekick.application.chat.ChatUserDetails
import com.github.uncomplexco.sidekick.application.chat.IncomingChatFile
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.application.chat.PublishedMessage
import com.github.uncomplexco.sidekick.application.chat.TurnLifecycle
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.turn.ResponseDelivery
import com.github.uncomplexco.sidekick.application.turn.ResponseMetadata

class StubChatAdapter(
    private val profiles: Map<String, ChatUserDetails> = emptyMap(),
    private val channels: Map<String, ChatChannelDetails> =
        mapOf("C123" to ChatChannelDetails(ChannelVisibility.PRIVATE)),
    private val history: List<ChatMessage> = emptyList(),
    private val channelLookup: (String) -> ChatChannelDetails? = { channels[it] },
) : ChatPlatformAdapter {
    val requestedUsers = mutableListOf<String>()
    val replies = mutableListOf<String>()
    val requestedProjects = mutableListOf<String>()
    val historyRequests = mutableListOf<ConversationId>()
    val lifecycleEvents = mutableListOf<String>()
    override val botUsername = "UBOT"
    private val output =
        object : TurnLifecycle, ResponseDelivery {
            override fun begin() {
                lifecycleEvents += "begin"
            }

            override fun progress(text: String?) {
                lifecycleEvents += "progress"
            }

            override fun end() {
                lifecycleEvents += "end"
            }

            override suspend fun markProcessing(message: IncomingMessage) {
                lifecycleEvents += "processing:${message.id}"
            }

            override suspend fun markCompleted(message: IncomingMessage) {
                lifecycleEvents += "completed:${message.id}"
            }

            override suspend fun markFailed(message: IncomingMessage) {
                lifecycleEvents += "failed:${message.id}"
            }

            override suspend fun deliver(
                response: AgentResponse,
                metadata: ResponseMetadata,
            ): PublishedMessage {
                replies += response.text
                return PublishedMessage("reply", 1000)
            }
        }
    override val turn = ChatTurn(delivery = output, lifecycle = output)

    override suspend fun loadHistory(conversationId: ConversationId): List<ChatMessage> {
        historyRequests += conversationId
        return history
    }

    override suspend fun ingestFiles(
        conversationId: ConversationId,
        files: List<IncomingChatFile>,
    ): List<IncomingChatFile> = files

    override suspend fun loadUserDetails(chatId: String): ChatUserDetails? {
        requestedUsers += chatId
        return profiles[chatId]
    }

    override suspend fun loadChannelDetails(channelId: String): ChatChannelDetails? {
        requestedProjects += channelId
        return channelLookup(channelId)
    }
}
