package com.github.uncomplexco.sidekick.application.tools.discord

import ai.koog.agents.core.tools.ToolBase
import com.github.uncomplexco.sidekick.application.chat.DiscordBackedChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.tools.asLlmTools

fun discordTools(
    chat: DiscordBackedChatPlatformAdapter,
    projectChannelId: String,
): List<ToolBase<*, *>> =
    DiscordHistoryTools(
            loadChannelHistory = { limit, cursor ->
                chat.loadChannelHistory(projectChannelId, limit, cursor)
            },
            loadThreadHistory = { threadId, limit, cursor ->
                chat.loadThreadHistory(projectChannelId, threadId, limit, cursor)
            },
        )
        .asLlmTools()
