package com.github.uncomplexco.sidekick.testing

import com.github.uncomplexco.sidekick.application.chat.ChatDestination
import com.github.uncomplexco.sidekick.application.chat.ChatMessageEvent
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.OutputChannel
import com.github.uncomplexco.sidekick.application.chat.TurnLifecycle
import com.github.uncomplexco.sidekick.application.turn.ResponseDelivery
import com.github.uncomplexco.sidekick.application.turn.TurnFactory

class StubTurnFactory(
    private val output: OutputChannel,
    val openedEvents: MutableList<ChatMessageEvent> = mutableListOf(),
) : TurnFactory {
    override fun interactive(platform: ChatPlatform, event: ChatMessageEvent): OutputChannel {
        openedEvents += event
        return output
    }

    override fun automation(
        platform: ChatPlatform,
        destination: ChatDestination,
        lifecycle: TurnLifecycle,
    ): OutputChannel = output.copy(lifecycle = lifecycle)

    override fun replyDelivery(platform: ChatPlatform, event: ChatMessageEvent): ResponseDelivery =
        output.delivery
}
