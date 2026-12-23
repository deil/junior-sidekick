package com.github.uncomplexco.sidekick.adapters.slack

import com.github.uncomplexco.sidekick.application.chat.ChatChannelDetails
import com.github.uncomplexco.sidekick.application.chat.SlackApiClient
import java.io.IOException

internal suspend fun loadSlackChannelDetails(
    slackApiClient: SlackApiClient,
    channelId: String,
): ChatChannelDetails? =
    try {
        slackApiClient.channelInfo(channelId).channel
    } catch (_: IOException) {
        null
    }
