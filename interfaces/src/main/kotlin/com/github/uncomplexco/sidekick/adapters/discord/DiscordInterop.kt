package com.github.uncomplexco.sidekick.adapters.discord

import com.github.uncomplexco.sidekick.application.chat.ChatSourceScope
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel
import org.slf4j.LoggerFactory

internal const val DISCORD_MESSAGE_LIMIT = 2_000

private val log =
    LoggerFactory.getLogger("com.github.uncomplexco.sidekick.adapters.discord.DiscordInterop")

internal data class DiscordSentMessage(
    val id: String,
    val createdAtMs: Long,
)

internal suspend fun JDA.projectChannel(source: ChatSourceScope): MessageChannel {
    val dmUserId = source.dmUserId ?: return guildChannel(source.channelId)
    return getPrivateChannelById(source.channelId)
        ?: withContext(Dispatchers.IO) {
            openPrivateChannelById(dmUserId).complete().also {
                log.info("Reopened Discord DM {}", it.id)
            }
        }
}

internal fun JDA.guildChannel(channelId: String): GuildMessageChannel =
    checkNotNull(getChannelById(GuildMessageChannel::class.java, channelId)) {
        "Discord channel $channelId is not active or visible."
    }

internal fun startDiscordTypingHeartbeat(
    scope: SidekickCoroutineScope,
    sendTyping: suspend () -> Unit,
    waitForRefresh: suspend () -> Unit = { delay(discordTypingRefreshIntervalMs()) },
): AutoCloseable {
    val job = scope.launch {
        while (true) {
            try {
                sendTyping()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                log.warn("Discord typing indicator update failed", error)
            }
            waitForRefresh()
        }
    }
    return AutoCloseable { job.cancel() }
}

internal fun discordTypingRefreshIntervalMs(): Long = DISCORD_TYPING_REFRESH_MS

internal fun splitDiscordMessage(text: String): List<String> {
    val chunks = mutableListOf<String>()
    var start = 0
    while (start < text.length) {
        var end = minOf(start + DISCORD_MESSAGE_LIMIT, text.length)
        if (end < text.length && Character.isHighSurrogate(text[end - 1])) end--
        chunks += text.substring(start, end)
        start = end
    }
    return chunks
}

private const val DISCORD_TYPING_INDICATOR_LIFETIME_MS = 10_000L
private const val DISCORD_TYPING_REFRESH_MARGIN_MS = 2_000L
private const val DISCORD_TYPING_REFRESH_MS =
    DISCORD_TYPING_INDICATOR_LIFETIME_MS - DISCORD_TYPING_REFRESH_MARGIN_MS
