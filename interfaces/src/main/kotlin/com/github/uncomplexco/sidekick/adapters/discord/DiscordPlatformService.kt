package com.github.uncomplexco.sidekick.adapters.discord

import com.github.uncomplexco.sidekick.adapters.ChatFileIngestor
import com.github.uncomplexco.sidekick.adapters.chat.ChatUiRenderer
import com.github.uncomplexco.sidekick.application.chat.ChatDestination
import com.github.uncomplexco.sidekick.application.chat.ChatMessageEvent
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.ChatSourceScope
import com.github.uncomplexco.sidekick.application.chat.DiscordBackedChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.chat.DiscordChannelHistoryMessage
import com.github.uncomplexco.sidekick.application.chat.DiscordChannelHistoryPage
import com.github.uncomplexco.sidekick.application.chat.DiscordThreadHistoryPage
import com.github.uncomplexco.sidekick.application.chat.IncomingChatFile
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageType
import com.github.uncomplexco.sidekick.application.chat.OutputChannel
import com.github.uncomplexco.sidekick.application.chat.sourceScope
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
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel
import net.dv8tion.jda.api.entities.emoji.Emoji
import net.dv8tion.jda.api.exceptions.ErrorResponseException
import net.dv8tion.jda.api.requests.ErrorResponse
import net.dv8tion.jda.api.utils.FileUpload
import net.dv8tion.jda.api.utils.data.DataArray
import net.dv8tion.jda.api.utils.data.DataObject
import net.dv8tion.jda.api.utils.messages.MessageCreateBuilder
import org.slf4j.LoggerFactory

internal class DiscordPlatformService(
    private val jda: JDA,
    private val fileIngestor: ChatFileIngestor,
    private val scope: SidekickCoroutineScope,
    private val renderer: ChatUiRenderer = ChatUiRenderer(),
) : DiscordBackedChatPlatformAdapter {
    override val platform = ChatPlatform.DISCORD
    override val botUsername: String
        get() = jda.selfUser.id

    override fun openTurn(event: ChatMessageEvent): OutputChannel =
        openTurn(
            when {
                event.threadId != null -> {
                    val threadId = requireNotNull(event.threadId)
                    suspend { existingThread(event.channelId, threadId) }
                }
                event.message.type == IncomingMessageType.ASSISTANT_MESSAGE ->
                    suspend { projectChannel(event.sourceScope(platform)) }
                else -> starterThread(event.channelId, event.message.id)
            }
        )

    override fun openTurn(destination: ChatDestination): OutputChannel = openTurn {
        when (destination) {
            is ChatDestination.Channel -> guildChannel(destination.channelId)
            is ChatDestination.Thread -> existingThread(destination.channelId, destination.threadId)
        }
    }

    private fun openTurn(replyChannel: suspend () -> MessageChannel): OutputChannel {
        val output =
            DiscordTurnOutput(
                scope = scope,
                updateReaction = ::updateReaction,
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
        return OutputChannel(delivery = output, lifecycle = output, adapter = this)
    }

    override suspend fun ingestFiles(
        conversationId: ConversationId,
        files: List<IncomingChatFile>,
    ): List<IncomingChatFile> = fileIngestor.ingest(conversationId, files)

    override suspend fun loadChannelHistory(
        source: ChatSourceScope,
        limit: Int,
        cursor: String?,
    ): DiscordChannelHistoryPage =
        projectChannel(source).loadDiscordHistoryPage(source.channelId, limit, cursor)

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

    private fun starterThread(channelId: String, threadId: String): suspend () -> ThreadChannel {
        // Discord assigns the starter message ID to the new thread, and JDA caches it on creation.
        val mutex = Mutex()
        var hasStarterThread = jda.getThreadChannelById(threadId) != null
        return {
            mutex.withLock {
                if (hasStarterThread) {
                    return@withLock existingThread(channelId, threadId)
                }
                val thread =
                    jda.getThreadChannelById(threadId)
                        ?: tryCreateStarterThread(channelId, threadId)
                hasStarterThread = true
                thread ?: existingThread(channelId, threadId)
            }
        }
    }

    private suspend fun tryCreateStarterThread(
        channelId: String,
        messageId: String,
    ): ThreadChannel? =
        try {
            withContext(Dispatchers.IO) {
                (guildChannel(channelId) as IThreadContainer)
                    .createThreadChannel(jda.selfUser.name, messageId)
                    .complete()
                    .also {
                        log.info("Created Discord thread {} from message {}", it.id, messageId)
                    }
            }
        } catch (error: ErrorResponseException) {
            if (error.errorResponse != ErrorResponse.THREAD_WITH_THIS_MESSAGE_ALREADY_EXISTS) {
                throw error
            }
            null
        }

    private suspend fun projectChannel(source: ChatSourceScope): MessageChannel {
        val dmUserId = source.dmUserId ?: return guildChannel(source.channelId)
        return jda.getPrivateChannelById(source.channelId)
            ?: withContext(Dispatchers.IO) {
                jda.openPrivateChannelById(dmUserId).complete().also {
                    log.info("Reopened Discord DM {}", it.id)
                }
            }
    }

    private fun guildChannel(channelId: String): GuildMessageChannel =
        checkNotNull(jda.getChannelById(GuildMessageChannel::class.java, channelId)) {
            "Discord channel $channelId is not active or visible."
        }

    private suspend fun existingThread(parentId: String, threadId: String): ThreadChannel =
        jda.getThreadChannelById(threadId)
            ?: withContext(Dispatchers.IO) {
                val threads = guildChannel(parentId).guild.retrieveActiveThreads().complete()
                log.info("Looked up active Discord thread {} in channel {}", threadId, parentId)
                requireNotNull(
                    threads.firstOrNull { it.id == threadId && it.parentChannel.id == parentId }
                ) {
                    "Discord thread $threadId is not active or visible."
                }
            }

    private suspend fun updateReaction(
        event: ChatMessageEvent,
        emoji: String,
        add: Boolean,
    ) {
        val channel =
            event.threadId?.let { existingThread(event.channelId, it) }
                ?: projectChannel(event.sourceScope(platform))
        val messageId = event.message.id
        withContext(Dispatchers.IO) {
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
