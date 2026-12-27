package com.github.uncomplexco.sidekick.adapters.discord

import com.github.uncomplexco.sidekick.adapters.ChatFileIngestor
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.ChatSourceScope
import com.github.uncomplexco.sidekick.application.chat.DiscordBackedChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.chat.DiscordChannelHistoryMessage
import com.github.uncomplexco.sidekick.application.chat.DiscordChannelHistoryPage
import com.github.uncomplexco.sidekick.application.chat.DiscordThreadHistoryPage
import com.github.uncomplexco.sidekick.application.chat.IncomingChatFile
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.entities.Message
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel
import org.slf4j.LoggerFactory

internal class DiscordPlatformService(
    private val jda: JDA,
    private val fileIngestor: ChatFileIngestor,
) : DiscordBackedChatPlatformAdapter {
    override val platform = ChatPlatform.DISCORD
    override val botUsername: String
        get() = jda.selfUser.id

    override suspend fun ingestFiles(
        conversationId: ConversationId,
        files: List<IncomingChatFile>,
    ): List<IncomingChatFile> = fileIngestor.ingest(conversationId, files)

    override suspend fun loadChannelHistory(
        source: ChatSourceScope,
        limit: Int,
        cursor: String?,
    ): DiscordChannelHistoryPage =
        jda.projectChannel(source).loadDiscordHistoryPage(source.channelId, limit, cursor)

    override suspend fun loadThreadHistory(
        source: ChatSourceScope,
        threadId: String,
        limit: Int,
        cursor: String?,
    ): DiscordThreadHistoryPage {
        val thread =
            requireNotNull(jda.getThreadChannelById(threadId)) {
                "Discord thread $threadId is not active or visible."
            }
        require(thread.parentChannel.id == source.channelId) {
            "Discord thread $threadId is not in channel ${source.channelId}."
        }
        val page = thread.loadDiscordHistoryPage(source.channelId, limit, cursor)
        return DiscordThreadHistoryPage(page.channelId, thread.id, page.messages, page.nextCursor)
    }

    private suspend fun MessageChannel.loadDiscordHistoryPage(
        resultChannelId: String,
        limit: Int,
        cursor: String?,
    ): DiscordChannelHistoryPage =
        loadDiscordChannelHistory(resultChannelId, limit, cursor) { before, pageSize ->
            withContext(Dispatchers.IO) {
                val messages =
                    if (before == null) {
                        history.retrievePast(pageSize).complete()
                    } else {
                        getHistoryBefore(before, pageSize).complete().retrievedHistory
                    }
                log.info("Loaded {} Discord history messages from {}", messages.size, id)
                messages.map { it.toDiscordChannelHistoryMessage() }
            }
        }

    private fun Message.toDiscordChannelHistoryMessage(): DiscordChannelHistoryMessage =
        DiscordChannelHistoryMessage(
            id = id,
            sentAt = timeCreated.toInstant().toString(),
            userId = author.id,
            username = author.globalName ?: author.name,
            isBot = author.isBot,
            text = contentRaw,
            threadId = startedThread?.id,
        )

    private companion object {
        val log = LoggerFactory.getLogger(DiscordPlatformService::class.java)
    }
}
