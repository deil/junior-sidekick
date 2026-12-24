package com.github.uncomplexco.sidekick.adapters.discord

import com.github.uncomplexco.sidekick.adapters.ChatFileIngestor
import com.github.uncomplexco.sidekick.adapters.MAX_MESSAGE_FILES
import com.github.uncomplexco.sidekick.adapters.chat.ChatUiRenderer
import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.agent.workspace.VirtualPathsFactory
import com.github.uncomplexco.sidekick.application.chat.ChannelKind
import com.github.uncomplexco.sidekick.application.chat.ChannelVisibility
import com.github.uncomplexco.sidekick.application.chat.ChatChannelDetails
import com.github.uncomplexco.sidekick.application.chat.ChatConversationId
import com.github.uncomplexco.sidekick.application.chat.ChatConversationKind
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.chat.DiscordChannelHistoryMessage
import com.github.uncomplexco.sidekick.application.chat.DiscordChannelHistoryPage
import com.github.uncomplexco.sidekick.application.chat.IncomingChatFile
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageType
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.application.utils.ImageSummarizer
import com.github.uncomplexco.sidekick.usecases.ReceiveChatMessageUsecase
import java.util.LinkedHashSet
import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.JDABuilder
import net.dv8tion.jda.api.entities.Message
import net.dv8tion.jda.api.entities.channel.concrete.ThreadChannel
import net.dv8tion.jda.api.events.message.MessageReceivedEvent
import net.dv8tion.jda.api.hooks.ListenerAdapter
import net.dv8tion.jda.api.requests.GatewayIntent
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

internal data class DiscordIncomingMessage(
    val id: String,
    val route: DiscordMessageRoute,
    val createdAtMs: Long,
    val authorId: String,
    val authorName: String,
    val text: String,
    val files: List<IncomingChatFile> = emptyList(),
    val kind: DiscordMessageKind,
    val isBot: Boolean = false,
    val isWebhook: Boolean = false,
    val channelName: String? = null,
    val guildId: String? = null,
)

internal enum class DiscordMessageKind {
    DIRECT_MESSAGE,
    GUILD_MENTION,
    GUILD_THREAD_MESSAGE,
    IGNORED_GUILD_MESSAGE,
}

internal fun Message.Attachment.toIncomingChatFile(): IncomingChatFile =
    IncomingChatFile(
        id = id,
        name = fileName,
        mimetype = contentType,
        filetype = fileExtension,
        urlPrivateDownload = url,
        permalink = url,
        localPath = null,
    )

internal fun discordMessageKind(
    isFromGuild: Boolean,
    isThread: Boolean,
    contentRaw: String,
    botId: String,
): DiscordMessageKind =
    when {
        !isFromGuild -> DiscordMessageKind.DIRECT_MESSAGE
        contentRaw.contains("<@$botId>") || contentRaw.contains("<@!$botId>") ->
            DiscordMessageKind.GUILD_MENTION
        isThread -> DiscordMessageKind.GUILD_THREAD_MESSAGE
        else -> DiscordMessageKind.IGNORED_GUILD_MESSAGE
    }

internal fun MessageReceivedEvent.toIncomingMessage(): DiscordIncomingMessage {
    val sourceChannel = channel
    val thread = sourceChannel as? ThreadChannel
    val projectChannel = thread?.parentMessageChannel ?: sourceChannel
    val needsStarterThread = isFromGuild && thread == null
    return DiscordIncomingMessage(
        id = message.id,
        route =
            DiscordMessageRoute(
                sourceChannel = sourceChannel,
                projectChannel = projectChannel,
                threadId = thread?.id,
                starterMessageId = message.id.takeIf { needsStarterThread },
                startedThread = if (needsStarterThread) message.startedThread else null,
            ),
        createdAtMs = message.timeCreated.toInstant().toEpochMilli(),
        authorId = author.id,
        authorName = author.globalName ?: author.name,
        text = message.contentRaw,
        files = message.attachments.take(MAX_MESSAGE_FILES).map { it.toIncomingChatFile() },
        kind = discordMessageKind(isFromGuild, thread != null, message.contentRaw, jda.selfUser.id),
        isBot = author.isBot,
        isWebhook = message.isWebhookMessage,
        channelName = projectChannel.name.takeIf { it.isNotBlank() },
        guildId = if (isFromGuild) guild.id else null,
    )
}

internal class DiscordIngress(
    private val platform: DiscordPlatformService,
    private val receive: suspend (ChatConversationId, IncomingMessage, ChatPlatformAdapter) -> Unit,
) {
    private val handledMessageIds = LinkedHashSet<String>()

    suspend fun receive(message: DiscordIncomingMessage) {
        if (message.kind == DiscordMessageKind.IGNORED_GUILD_MESSAGE) return
        if (message.isBot || message.isWebhook || !admit(message.id)) return
        val text = message.text.trim()
        if (text.isEmpty() && message.files.isEmpty()) return

        val isDirect = message.kind == DiscordMessageKind.DIRECT_MESSAGE
        val route = message.route
        receive(
            ChatConversationId(
                channelId = route.projectChannel.id,
                threadId = route.threadId,
                platform = ChatPlatform.DISCORD,
                kind =
                    when (message.kind) {
                        DiscordMessageKind.DIRECT_MESSAGE -> ChatConversationKind.DIRECT_MESSAGE
                        DiscordMessageKind.GUILD_MENTION -> ChatConversationKind.CHANNEL
                        DiscordMessageKind.GUILD_THREAD_MESSAGE -> ChatConversationKind.CHANNEL
                        DiscordMessageKind.IGNORED_GUILD_MESSAGE ->
                            error("Ignored guild messages must not reach mapping")
                    },
            ),
            IncomingMessage(
                id = message.id,
                createdAtMs = message.createdAtMs,
                sender = MessageAuthor(message.authorId, message.authorName),
                text = text,
                files = message.files,
                type =
                    when (message.kind) {
                        DiscordMessageKind.DIRECT_MESSAGE -> IncomingMessageType.ASSISTANT_MESSAGE
                        DiscordMessageKind.GUILD_MENTION -> IncomingMessageType.EXPLICIT_MENTION
                        DiscordMessageKind.GUILD_THREAD_MESSAGE ->
                            IncomingMessageType.PASSIVE_MESSAGE
                        DiscordMessageKind.IGNORED_GUILD_MESSAGE ->
                            error("Ignored guild messages must not reach mapping")
                    },
            ),
            platform.adapterFor(
                route,
                ChatChannelDetails(
                    visibility =
                        if (isDirect) ChannelVisibility.DIRECT_MESSAGE
                        else ChannelVisibility.PRIVATE,
                    kind = if (isDirect) ChannelKind.DM else ChannelKind.CHANNEL,
                    workspaceId = message.guildId,
                    name = message.channelName,
                ),
            ),
        )
    }

    private fun admit(messageId: String): Boolean =
        synchronized(handledMessageIds) {
            if (!handledMessageIds.add(messageId)) return@synchronized false
            if (handledMessageIds.size > MAX_HANDLED_MESSAGES) {
                handledMessageIds.remove(handledMessageIds.first())
            }
            true
        }

    private companion object {
        const val MAX_HANDLED_MESSAGES = 1_024
    }
}

internal suspend fun loadDiscordChannelHistory(
    channelId: String,
    limit: Int,
    cursor: String?,
    loadPage: suspend (String?, Int) -> List<DiscordChannelHistoryMessage>,
): DiscordChannelHistoryPage {
    val loaded = mutableListOf<DiscordChannelHistoryMessage>()
    var before = cursor
    var exhausted = false
    while (loaded.size <= limit && !exhausted) {
        val pageSize = minOf(100, limit + 1 - loaded.size)
        val page = loadPage(before, pageSize)
        loaded += page
        before = page.lastOrNull()?.id
        exhausted = page.size < pageSize
    }

    val messages = loaded.take(limit)
    return DiscordChannelHistoryPage(
        channelId = channelId,
        messages = messages,
        nextCursor = messages.lastOrNull()?.id?.takeIf { loaded.size > limit },
    )
}

@Configuration
@ConditionalOnProperty(prefix = "adapters.chat", name = ["platform"], havingValue = "discord")
class DiscordConfiguration {
    @Bean(destroyMethod = "shutdownNow")
    fun discordGateway(
        @Value("\${adapters.discord.bot.token}") token: String,
        agentConfig: AgentConfig,
        selectedChatPlatform: ChatPlatform,
        incoming: ReceiveChatMessageUsecase,
        scope: SidekickCoroutineScope,
        virtualPathsFactory: VirtualPathsFactory,
        imageSummarizer: ImageSummarizer,
        renderer: ChatUiRenderer,
    ): JDA {
        check(selectedChatPlatform == ChatPlatform.DISCORD)
        val jda =
            JDABuilder.createLight(
                    token,
                    GatewayIntent.DIRECT_MESSAGES,
                    GatewayIntent.GUILD_MESSAGES,
                    GatewayIntent.MESSAGE_CONTENT,
                )
                .build()
                .awaitReady()
        val platform =
            DiscordPlatformService(
                jda,
                ChatFileIngestor(virtualPathsFactory, imageSummarizer),
                scope,
                renderer,
            )
        val ingress =
            DiscordIngress(platform) { conversationId, message, chat ->
                incoming.execute(ReceiveChatMessageUsecase.Command(conversationId, message, chat))
            }
        val listener =
            object : ListenerAdapter() {
                override fun onMessageReceived(event: MessageReceivedEvent) {
                    val message =
                        runCatching { event.toIncomingMessage() }
                            .onFailure { log.error("Discord message handling failed", it) }
                            .getOrNull() ?: return
                    scope.launch {
                        runCatching { ingress.receive(message) }
                            .onFailure { log.error("Discord message handling failed", it) }
                    }
                }
            }
        agentConfig.botUsername = platform.botUsername
        jda.addEventListener(listener)
        return jda
    }

    private companion object {
        val log = LoggerFactory.getLogger(DiscordConfiguration::class.java)
    }
}
