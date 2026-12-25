package com.github.uncomplexco.sidekick.adapters.slack

import com.github.uncomplexco.sidekick.application.chat.ChatChannelDetails
import com.github.uncomplexco.sidekick.application.chat.ChatDestination
import com.github.uncomplexco.sidekick.application.chat.ChatMessage
import com.github.uncomplexco.sidekick.application.chat.ChatTurn
import com.github.uncomplexco.sidekick.application.chat.ChatUserDetails
import com.github.uncomplexco.sidekick.application.chat.IncomingChatFile
import com.github.uncomplexco.sidekick.application.chat.SlackApiClient
import com.github.uncomplexco.sidekick.application.chat.SlackBackedChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.conversation.ConversationId

internal class AutomationSlackChatPlatformAdapter(
    private val slack: SlackPlatformService,
    destination: ChatDestination.Channel,
    override val botUsername: String,
) : SlackBackedChatPlatformAdapter {
    override val slackApiClient: SlackApiClient = slack.lookups
    private val output = SlackTurnOutput(slack, destination)
    override val turn = ChatTurn(delivery = output, lifecycle = output)

    override suspend fun loadHistory(conversationId: ConversationId): List<ChatMessage> =
        emptyList()

    override suspend fun loadUserDetails(chatId: String): ChatUserDetails? =
        slack.loadUserDetails(chatId)

    override suspend fun loadChannelDetails(channelId: String): ChatChannelDetails? =
        slack.loadChannelDetails(channelId)

    override suspend fun ingestFiles(
        conversationId: ConversationId,
        files: List<IncomingChatFile>,
    ): List<IncomingChatFile> = emptyList()
}
