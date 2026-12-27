package com.github.uncomplexco.sidekick.application.turn

import com.github.uncomplexco.sidekick.application.chat.ChatDestination
import com.github.uncomplexco.sidekick.application.chat.ChatMessageEvent
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.OutputChannel
import com.github.uncomplexco.sidekick.application.chat.TurnLifecycle

interface TurnFactory {
    fun interactive(platform: ChatPlatform, event: ChatMessageEvent): OutputChannel

    fun automation(
        platform: ChatPlatform,
        destination: ChatDestination,
        lifecycle: TurnLifecycle,
    ): OutputChannel

    fun replyDelivery(platform: ChatPlatform, event: ChatMessageEvent): ResponseDelivery
}
