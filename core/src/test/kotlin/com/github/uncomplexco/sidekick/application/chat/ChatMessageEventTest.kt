package com.github.uncomplexco.sidekick.application.chat

import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import kotlin.test.assertEquals
import kotlinx.serialization.json.Json
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.NullSource
import org.junit.jupiter.params.provider.ValueSource

class ChatMessageEventTest {
    @ParameterizedTest(name = "event with thread ID {0} round-trips through JSON")
    @NullSource
    @ValueSource(strings = ["thread-456"])
    fun `event data survives a JSON round trip`(threadId: String?) {
        val event =
            ChatMessageEvent(
                channelId = "channel-123",
                threadId = threadId,
                message =
                    IncomingMessage(
                        id = "message-789",
                        createdAtMs = 1_700_000_000_123,
                        sender = MessageAuthor("user-123", "Alice"),
                        text = "Please review this.",
                        type = IncomingMessageType.EXPLICIT_MENTION,
                        files =
                            listOf(
                                IncomingChatFile(
                                    id = "file-123",
                                    name = "note.txt",
                                    mimetype = "text/plain",
                                    filetype = "txt",
                                    urlPrivateDownload = "https://example.test/download/file-123",
                                    permalink = "https://example.test/files/file-123",
                                    localPath = null,
                                    summary = "Draft note",
                                )
                            ),
                    ),
            )

        val decoded = Json.decodeFromString<ChatMessageEvent>(Json.encodeToString(event))

        assertEquals(event, decoded)
    }
}
