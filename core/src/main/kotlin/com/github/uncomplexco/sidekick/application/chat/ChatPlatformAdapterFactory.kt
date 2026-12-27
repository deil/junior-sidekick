package com.github.uncomplexco.sidekick.application.chat

class ChatPlatformAdapterFactory(private val adapters: Iterable<ChatPlatformAdapter>) {
    fun find(platform: ChatPlatform): ChatPlatformAdapter? = adapters.firstOrNull {
        it.platform == platform
    }
}
