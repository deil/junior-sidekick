package com.github.uncomplexco.sidekick.adapters.slack

import com.github.uncomplexco.sidekick.application.chat.ChatChannelDetails
import com.github.uncomplexco.sidekick.application.chat.ChatMessage
import com.github.uncomplexco.sidekick.application.chat.ChatUserDetails
import com.github.uncomplexco.sidekick.application.chat.IncomingChatFile
import com.github.uncomplexco.sidekick.application.chat.SlackApiClient
import com.github.uncomplexco.sidekick.application.chat.SlackBackedChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.chat.TurnLifecycle
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.turn.ResponseDelivery

internal class AutomationSlackChatPlatformAdapter(
    private val slack: SlackPlatformService,
    channelId: String,
    override val botUsername: String,
) : SlackBackedChatPlatformAdapter {
    override val slackApiClient: SlackApiClient = slack.lookups
    private val output = SlackTurnOutput(slack, channelId, threadId = null)
    override val lifecycle: TurnLifecycle = output
    override val delivery: ResponseDelivery = output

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
