package com.github.uncomplexco.sidekick.adapters.discord

import com.github.uncomplexco.sidekick.adapters.ChatFileIngestor
import com.github.uncomplexco.sidekick.adapters.chat.ChatUiRenderer
import com.github.uncomplexco.sidekick.application.chat.ChatChannelDetails
import com.github.uncomplexco.sidekick.application.chat.ChatDestination
import com.github.uncomplexco.sidekick.application.chat.DiscordChannelHistoryMessage
import com.github.uncomplexco.sidekick.application.chat.DiscordChannelHistoryPage
import com.github.uncomplexco.sidekick.application.chat.DiscordThreadHistoryPage
import com.github.uncomplexco.sidekick.application.chat.IncomingChatFile
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.application.turn.ReplyAttachment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import net.dv8tion.jda.api.EmbedBuilder
import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.components.MessageTopLevelComponent
import net.dv8tion.jda.api.components.utils.ComponentDeserializer
import net.dv8tion.jda.api.entities.Message
import net.dv8tion.jda.api.entities.channel.attribute.IThreadContainer
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel
import net.dv8tion.jda.api.entities.emoji.Emoji
import net.dv8tion.jda.api.utils.FileUpload
import net.dv8tion.jda.api.utils.data.DataArray
import net.dv8tion.jda.api.utils.data.DataObject
import net.dv8tion.jda.api.utils.messages.MessageCreateBuilder
import org.slf4j.LoggerFactory

internal data class DiscordMessageRoute(
    val sourceChannel: MessageChannel,
    val projectChannel: MessageChannel,
    val threadId: String?,
    val starterMessageId: String?,
    val startedThread: ThreadChannel?,
) {
    val destination: ChatDestination =
        (threadId ?: starterMessageId)?.let { ChatDestination.Thread(projectChannel.id, it) }
            ?: ChatDestination.Channel(projectChannel.id)
}

internal class DiscordPlatformService(
    private val jda: JDA,
    private val fileIngestor: ChatFileIngestor,
    private val scope: SidekickCoroutineScope,
    private val renderer: ChatUiRenderer = ChatUiRenderer(),
) {
    val botUsername: String
        get() = jda.selfUser.id

    fun adapterFor(
        route: DiscordMessageRoute,
        projectChannelDetails: ChatChannelDetails,
    ): DiscordChatPlatformAdapter {
        val replyChannel = replyChannelResolver(route)
        val output =
            DiscordTurnOutput(
                scope = scope,
                updateReaction = { messageId, emoji, add ->
                    updateReaction(route, messageId, emoji, add)
                },
                startTyping = {
                    startDiscordTypingHeartbeat(
                        scope,
                        sendTyping = {
                            val channel = replyChannel()
                            withContext(Dispatchers.IO) {
                                channel.sendTyping().complete()
                                log.info("Sent Discord typing indicator in {}", channel.id)
                            }
                        },
                    )
                },
                upload = { upload(replyChannel(), it) },
                edit = { messageId, text -> edit(replyChannel(), messageId, text) },
                renderer = renderer,
                sendCard = { sendCard(it, replyChannel) },
                send = { send(replyChannel(), it) },
            )
        return DiscordChatPlatformAdapter(this, route, projectChannelDetails, output)
    }

    suspend fun ingestFiles(
        conversationId: ConversationId,
        files: List<IncomingChatFile>,
    ): List<IncomingChatFile> = fileIngestor.ingest(conversationId, files)

    suspend fun loadChannelHistory(
        route: DiscordMessageRoute,
        limit: Int,
        cursor: String?,
    ): DiscordChannelHistoryPage =
        route.projectChannel.loadDiscordHistoryPage(route.projectChannel.id, limit, cursor)

    suspend fun loadThreadHistory(
        route: DiscordMessageRoute,
        threadId: String,
        limit: Int,
        cursor: String?,
    ): DiscordThreadHistoryPage {
        val thread =
            requireNotNull(jda.getThreadChannelById(threadId)) {
                "Discord thread $threadId is not active or visible."
            }
        val projectChannelId = route.projectChannel.id
        require(thread.parentChannel.id == projectChannelId) {
            "Discord thread $threadId is not in channel $projectChannelId."
        }
        val page = thread.loadDiscordHistoryPage(projectChannelId, limit, cursor)
        return DiscordThreadHistoryPage(page.channelId, thread.id, page.messages, page.nextCursor)
    }

    private fun replyChannelResolver(route: DiscordMessageRoute): suspend () -> MessageChannel {
        val threadId =
            when (val destination = route.destination) {
                is ChatDestination.Channel -> return { route.projectChannel }
                is ChatDestination.Thread -> destination.threadId
            }
        if (route.sourceChannel.id == threadId) return { route.sourceChannel }
        route.startedThread?.let { thread ->
            return { thread }
        }

        // Discord assigns the starter message ID to the new thread.
        val mutex = Mutex()
        var resolvedThread: ThreadChannel? = null
        return {
            mutex.withLock {
                resolvedThread
                    ?: run {
                        val thread =
                            jda.getThreadChannelById(threadId)
                                ?: run {
                                    check(
                                        route.threadId == null && route.starterMessageId == threadId
                                    ) {
                                        "Discord thread $threadId is not active or visible."
                                    }
                                    withContext(Dispatchers.IO) { createThread(route, threadId) }
                                }
                        resolvedThread = thread
                        thread
                    }
            }
        }
    }

    private fun createThread(route: DiscordMessageRoute, starterMessageId: String): ThreadChannel =
        (route.sourceChannel as IThreadContainer)
            .createThreadChannel(jda.selfUser.name, starterMessageId)
            .complete()
            .also { log.info("Created Discord thread {} from message {}", it.id, starterMessageId) }

    private suspend fun updateReaction(
        route: DiscordMessageRoute,
        messageId: String,
        emoji: String,
        add: Boolean,
    ) {
        withContext(Dispatchers.IO) {
            val channel = route.sourceChannel
            val reaction = Emoji.fromUnicode(emoji)
            val action =
                if (add) channel.addReactionById(messageId, reaction)
                else channel.removeReactionById(messageId, reaction)
            action.complete()
            log.info(
                "Updated Discord reaction in {} on {}: {} add={}",
                channel.id,
                messageId,
                emoji,
                add,
            )
        }
    }

    private suspend fun send(channel: MessageChannel, text: String): DiscordSentMessage =
        withContext(Dispatchers.IO) {
            channel
                .sendMessage(text)
                .setAllowedMentions(emptyList())
                .complete()
                .toDiscordSentMessage()
                .also { log.info("Posted Discord message {} in {}", it.id, channel.id) }
        }

    private suspend fun edit(channel: MessageChannel, messageId: String, text: String) {
        withContext(Dispatchers.IO) {
            channel.editMessageById(messageId, text).setAllowedMentions(emptyList()).complete()
            log.info("Edited Discord progress message {} in {}", messageId, channel.id)
        }
    }

    private suspend fun upload(
        channel: MessageChannel,
        attachment: ReplyAttachment,
    ): DiscordSentMessage =
        withContext(Dispatchers.IO) {
            FileUpload.fromData(attachment.path.toFile(), attachment.name).use { file ->
                channel
                    .sendFiles(file)
                    .setAllowedMentions(emptyList())
                    .complete()
                    .toDiscordSentMessage()
            }
        }

    private suspend fun sendCard(
        payload: JsonObject,
        replyChannel: suspend () -> MessageChannel,
    ): DiscordSentMessage {
        val data =
            MessageCreateBuilder()
                .addEmbeds(
                    payload.getValue("embeds").jsonArray.map {
                        EmbedBuilder.fromData(DataObject.fromJson(it.toString())).build()
                    }
                )
                .addComponents(
                    ComponentDeserializer(emptyList())
                        .deserializeAs(
                            MessageTopLevelComponent::class.java,
                            DataArray.fromJson(payload.getValue("components").toString()),
                        )
                        .toList()
                )
                .build()
        val channel = replyChannel()
        return withContext(Dispatchers.IO) {
            channel
                .sendMessage(data)
                .setAllowedMentions(emptyList())
                .complete()
                .toDiscordSentMessage()
        }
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

    private fun Message.toDiscordSentMessage() =
        DiscordSentMessage(id, timeCreated.toInstant().toEpochMilli())

    private companion object {
        val log = LoggerFactory.getLogger(DiscordPlatformService::class.java)
    }
}
