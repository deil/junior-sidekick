package com.github.uncomplexco.sidekick.application.tools.discord

import ai.koog.agents.core.tools.ToolBase
import com.github.uncomplexco.sidekick.application.chat.ChatSourceScope
import com.github.uncomplexco.sidekick.application.chat.DiscordBackedChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.tools.asLlmTools

fun discordTools(
    chat: DiscordBackedChatPlatformAdapter,
    source: ChatSourceScope,
): List<ToolBase<*, *>> =
    DiscordHistoryTools(
            loadChannelHistory = { limit, cursor ->
                chat.loadChannelHistory(source, limit, cursor)
            },
            loadThreadHistory = { threadId, limit, cursor ->
                chat.loadThreadHistory(source, threadId, limit, cursor)
            },
        )
        .asLlmTools()
