package com.github.uncomplexco.sidekick.adapters.slack

import com.github.uncomplexco.sidekick.adapters.ChatFileIngestor
import com.github.uncomplexco.sidekick.adapters.MAX_MESSAGE_FILES
import com.github.uncomplexco.sidekick.application.agent.workspace.VirtualPathsFactory
import com.github.uncomplexco.sidekick.application.chat.ChatChannelDetails
import com.github.uncomplexco.sidekick.application.chat.ChatMessage
import com.github.uncomplexco.sidekick.application.chat.ChatMessageEvent
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.ChatUserDetails
import com.github.uncomplexco.sidekick.application.chat.IncomingChatFile
import com.github.uncomplexco.sidekick.application.chat.SlackApiClient
import com.github.uncomplexco.sidekick.application.chat.SlackBackedChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.conversation.SessionMessageRole
import com.github.uncomplexco.sidekick.application.utils.ImageSummarizer
import com.github.uncomplexco.sidekick.application.utils.Loggers
import com.slack.api.bolt.context.builtin.EventContext
import com.slack.api.methods.MethodsClient
import com.slack.api.model.Attachment
import com.slack.api.model.File as SlackFile
import java.net.http.HttpClient
import java.time.Duration

internal class SlackPlatformService(
    val client: MethodsClient,
    slackLookups: SlackApiClientImpl,
    private val fileIngestor: SlackFileIngestor,
    val botUserId: String,
    private val botId: String?,
) : SlackBackedChatPlatformAdapter {
    override val platform = ChatPlatform.SLACK
    override val botUsername: String = botUserId
    val lookups = slackLookups.forClient { client }
    override val slackApiClient: SlackApiClient = lookups

    suspend fun messageAuthor(userId: String): MessageAuthor = toMessageAuthor(userId, lookups)

    override suspend fun loadUserDetails(chatId: String): ChatUserDetails? =
        loadSlackUserDetails(lookups, chatId)

    override suspend fun loadChannelDetails(channelId: String): ChatChannelDetails? =
        loadSlackChannelDetails(lookups, channelId)

    override suspend fun loadHistory(
        event: ChatMessageEvent,
        conversationId: ConversationId,
    ): List<ChatMessage> {
        val threadTs = event.threadId ?: return emptyList()
        val response = client.conversationsReplies { req ->
            req.channel(event.channelId)
            req.ts(threadTs)
        }

        if (!response.isOk) {
            Loggers.SLACK.warn(
                "Slack thread history load rejected for {} in {}",
                threadTs,
                event.channelId,
            )
            return emptyList()
        }

        val messages =
            response.messages.orEmpty().mapNotNull {
                val text = it.text.trim()
                if (it.ts == event.message.id) return@mapNotNull null

                val files =
                    fileIngestor.ingest(
                        conversationId,
                        incomingChatFiles(it.files, it.attachments),
                        summarizeImages = false,
                    )
                if (text.isBlank() && files.isEmpty()) return@mapNotNull null

                val botMessage = it.user == botUserId || (it.botId != null && it.botId == botId)
                val author =
                    when {
                        botMessage -> null
                        it.botId != null ->
                            MessageAuthor(
                                username = it.user ?: it.botId,
                                fullName = it.botProfile?.name ?: it.username ?: it.botId,
                            )
                        else -> messageAuthor(it.user)
                    }

                ChatMessage(
                    id = it.ts,
                    role =
                        if (botMessage) SessionMessageRole.ASSISTANT else SessionMessageRole.USER,
                    author = author,
                    text = text,
                    timestamp = slackTsToMillis(it.ts),
                    files = files,
                )
            }
        Loggers.SLACK.info(
            "Loaded {} Slack history messages for thread {} in {}",
            messages.size,
            threadTs,
            event.channelId,
        )
        return messages
    }

    override suspend fun ingestFiles(
        conversationId: ConversationId,
        files: List<IncomingChatFile>,
    ): List<IncomingChatFile> = fileIngestor.ingest(conversationId, files)
}

internal fun incomingChatFiles(
    files: List<SlackFile>?,
    attachments: List<Attachment>?,
): List<IncomingChatFile> {
    val directFiles = files.toIncomingChatFiles()
    return directFiles.ifEmpty {
        attachments.orEmpty().flatMap { it.files.orEmpty() }.toIncomingChatFiles()
    }
}

class SlackFileIngestor(
    slackBotToken: String,
    virtualPathsFactory: VirtualPathsFactory,
    imageSummarizer: ImageSummarizer,
    httpClient: HttpClient =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build(),
) {
    private val delegate =
        ChatFileIngestor(virtualPathsFactory, imageSummarizer, httpClient, "Bearer $slackBotToken")

    suspend fun ingest(
        conversationId: ConversationId,
        files: List<IncomingChatFile>,
        summarizeImages: Boolean = true,
    ): List<IncomingChatFile> = delegate.ingest(conversationId, files, summarizeImages)
}

private fun List<SlackFile>?.toIncomingChatFiles(): List<IncomingChatFile> =
    this.orEmpty()
        .asSequence()
        .mapNotNull { file ->
            IncomingChatFile(
                id = file.id ?: return@mapNotNull null,
                name = file.name ?: return@mapNotNull null,
                mimetype = file.mimetype,
                filetype = file.filetype,
                permalink = file.permalink ?: return@mapNotNull null,
                urlPrivateDownload = file.urlPrivateDownload ?: return@mapNotNull null,
                localPath = null,
            )
        }
        .take(MAX_MESSAGE_FILES)
        .toList()

internal fun slackTsToMillis(ts: String): Long = (ts.toDouble().times(1000)).toLong()

internal fun isBotsOwnMessage(
    senderBotId: String?,
    ctx: EventContext,
): Boolean = senderBotId != null && senderBotId == ctx.botUserId

internal fun containsMention(
    text: String,
    username: String,
): Boolean = text.contains("<@$username>")
