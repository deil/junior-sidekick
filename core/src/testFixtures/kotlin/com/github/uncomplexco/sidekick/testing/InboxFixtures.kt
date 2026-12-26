package com.github.uncomplexco.sidekick.testing

import com.github.uncomplexco.sidekick.application.chat.ChatMessageEvent
import com.github.uncomplexco.sidekick.ports.InboxItem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement

fun InboxItem.chatEvent(): ChatMessageEvent {
    check(type == "chat:Message") { "Expected chat:Message, got $type" }
    return Json.decodeFromJsonElement(payload)
}
