package com.github.uncomplexco.sidekick.adapters.chat

import com.github.uncomplexco.sidekick.adapters.discord.DiscordMessages
import com.github.uncomplexco.sidekick.adapters.slack.SlackResponseDelivery
import com.github.uncomplexco.sidekick.adapters.slack.SlackTurnLifecycle
import com.github.uncomplexco.sidekick.application.chat.ChatDestination
import com.github.uncomplexco.sidekick.application.chat.ChatMessageEvent
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapterFactory
import com.github.uncomplexco.sidekick.application.chat.OutputChannel
import com.github.uncomplexco.sidekick.application.chat.TurnLifecycle
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.application.turn.ResponseDelivery
import com.github.uncomplexco.sidekick.application.turn.TurnFactory
import com.slack.api.methods.MethodsClient
import org.springframework.stereotype.Component

@Component
internal class DefaultTurnFactory(
    private val chatAdapters: ChatPlatformAdapterFactory,
    private val scope: SidekickCoroutineScope,
    private val renderer: ChatUiRenderer,
    private val slackClient: MethodsClient? = null,
    private val discord: DiscordMessages? = null,
) : TurnFactory {
    override fun interactive(platform: ChatPlatform, event: ChatMessageEvent): OutputChannel =
        when (platform) {
            ChatPlatform.SLACK -> {
                val client = slackClient()
                val threadTs = event.threadId ?: event.message.id
                OutputChannel(
                    delivery = SlackResponseDelivery(client, renderer, event.channelId, threadTs),
                    lifecycle = SlackTurnLifecycle(client, scope, event.channelId, threadTs),
                    adapter = chatAdapters.find(platform),
                )
            }
            ChatPlatform.DISCORD -> {
                val messages = discordMessages()
                val replyChannel = messages.replyChannel(event)
                OutputChannel(
                    delivery = messages.delivery(replyChannel),
                    lifecycle = messages.lifecycle(replyChannel),
                    adapter = chatAdapters.find(platform),
                )
            }
        }

    override fun automation(
        platform: ChatPlatform,
        destination: ChatDestination,
        lifecycle: TurnLifecycle,
    ): OutputChannel {
        val delivery =
            when (platform) {
                ChatPlatform.SLACK ->
                    SlackResponseDelivery(
                        slackClient(),
                        renderer,
                        destination.channelId,
                        (destination as? ChatDestination.Thread)?.threadId,
                    )
                ChatPlatform.DISCORD -> discordMessages().delivery(destination)
            }
        return OutputChannel(delivery, lifecycle, adapter = chatAdapters.find(platform))
    }

    override fun replyDelivery(platform: ChatPlatform, event: ChatMessageEvent): ResponseDelivery =
        when (platform) {
            ChatPlatform.SLACK ->
                SlackResponseDelivery(
                    slackClient(),
                    renderer,
                    event.channelId,
                    event.threadId ?: event.message.id,
                )
            ChatPlatform.DISCORD -> {
                val messages = discordMessages()
                messages.delivery(messages.replyChannel(event))
            }
        }

    private fun slackClient(): MethodsClient =
        checkNotNull(slackClient) { "Slack chat output is not configured" }

    private fun discordMessages(): DiscordMessages =
        checkNotNull(discord) { "Discord chat output is not configured" }
}
