package com.github.uncomplexco.sidekick.testing

import com.github.uncomplexco.sidekick.application.agent.AgentResponse
import com.github.uncomplexco.sidekick.application.chat.ChannelVisibility
import com.github.uncomplexco.sidekick.application.chat.ChatChannelDetails
import com.github.uncomplexco.sidekick.application.chat.ChatDestination
import com.github.uncomplexco.sidekick.application.chat.ChatMessage
import com.github.uncomplexco.sidekick.application.chat.ChatMessageEvent
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.chat.ChatUserDetails
import com.github.uncomplexco.sidekick.application.chat.IncomingChatFile
import com.github.uncomplexco.sidekick.application.chat.OutputChannel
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
    override val platform: ChatPlatform = ChatPlatform.SLACK,
) : ChatPlatformAdapter {
    val requestedUsers = mutableListOf<String>()
    val replies = mutableListOf<String>()
    val requestedProjects = mutableListOf<String>()
    val historyRequests = mutableListOf<ConversationId>()
    val lifecycleEvents = mutableListOf<String>()
    val openedEvents = mutableListOf<ChatMessageEvent>()
    val processingEvents = mutableListOf<ChatMessageEvent>()
    val completedEvents = mutableListOf<ChatMessageEvent>()
    override val botUsername = "UBOT"
    private val turnOutput =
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

            override suspend fun markProcessing(event: ChatMessageEvent) {
                processingEvents += event
                lifecycleEvents += "processing:${event.message.id}"
            }

            override suspend fun markCompleted(event: ChatMessageEvent) {
                completedEvents += event
                lifecycleEvents += "completed:${event.message.id}"
            }

            override suspend fun markFailed(event: ChatMessageEvent) {
                lifecycleEvents += "failed:${event.message.id}"
            }

            override suspend fun deliver(
                response: AgentResponse,
                metadata: ResponseMetadata,
            ): PublishedMessage {
                replies += response.text
                return PublishedMessage("reply", 1000)
            }
        }
    val output = OutputChannel(delivery = turnOutput, lifecycle = turnOutput, adapter = this)

    override fun openTurn(event: ChatMessageEvent): OutputChannel {
        openedEvents += event
        return output
    }

    override fun openTurn(destination: ChatDestination): OutputChannel = output

    override suspend fun loadHistory(
        event: ChatMessageEvent,
        conversationId: ConversationId,
    ): List<ChatMessage> {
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
