package com.github.uncomplexco.sidekick.adapters.discord

import com.github.uncomplexco.sidekick.adapters.chat.ChatUiRenderer
import com.github.uncomplexco.sidekick.application.agent.AgentResponse
import com.github.uncomplexco.sidekick.application.chat.ChatDestination
import com.github.uncomplexco.sidekick.application.context.SystemPromptBuilder
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.application.turn.ReplyAttachment
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DiscordAttachmentReplyTest {
    @TempDir lateinit var dir: Path
    private val scope = SidekickCoroutineScope()
    private val gateway = DiscordJdaTestGateway()
    private val messages = DiscordMessages(gateway.jda, scope, ChatUiRenderer())

    @AfterEach fun closeScope() = scope.close()

    @Test
    fun `reply uploads generated attachments and sends text`() = runBlocking {
        val attachment = attachment()
        val sent = mutableListOf<String>()
        val uploaded = mutableListOf<Pair<String, String>>()
        val channel = gateway.guildChannel("100")
        gateway.upload(channel) {
            uploaded += it.name to it.data.readBytes().decodeToString()
            DiscordSentMessage("file-reply", 2)
        }
        gateway.send(channel) {
            sent += it
            DiscordSentMessage("reply", 3)
        }
        val delivery = messages.delivery(ChatDestination.Channel(channel.id))

        val result = delivery.deliver(AgentResponse("Ready.", listOf(attachment)))

        assertEquals(listOf("Ready."), sent)
        assertEquals(listOf("report.csv" to "report"), uploaded)
        assertEquals("reply", result.messageId)
        assertEquals(3, result.timestamp)
    }

    @Test
    fun `attachment-only reply returns uploaded message metadata`() = runBlocking {
        val attachment = attachment()
        val uploaded = mutableListOf<String>()
        val channel = gateway.guildChannel("100")
        gateway.upload(channel) {
            uploaded += it.name
            DiscordSentMessage("file-reply", 42)
        }
        gateway.send(channel) { error("No text should be sent") }
        val delivery = messages.delivery(ChatDestination.Channel(channel.id))

        val result = delivery.deliver(AgentResponse("", listOf(attachment)))

        assertEquals(listOf("report.csv"), uploaded)
        assertEquals("file-reply", result.messageId)
        assertEquals(42, result.timestamp)
    }

    @Test
    fun `no-reply marker does not suppress attachments`() = runBlocking {
        val attachment = attachment()
        val uploaded = mutableListOf<String>()
        val channel = gateway.guildChannel("100")
        gateway.upload(channel) {
            uploaded += it.name
            DiscordSentMessage("file-reply", 42)
        }
        gateway.send(channel) { error("No text should be sent") }
        val delivery = messages.delivery(ChatDestination.Channel(channel.id))

        val result =
            delivery.deliver(AgentResponse(SystemPromptBuilder.NO_REPLY_MARKER, listOf(attachment)))

        assertEquals(listOf("report.csv"), uploaded)
        assertEquals("file-reply", result.messageId)
    }

    @Test
    fun `failed attachment upload does not prevent text reply`() = runBlocking {
        val attachment = attachment()
        val sent = mutableListOf<String>()
        val attemptedUploads = mutableListOf<String>()
        val channel = gateway.guildChannel("100")
        gateway.upload(channel) {
            attemptedUploads += it.name
            throw IOException("Upload failed")
        }
        gateway.send(channel) {
            sent += it
            DiscordSentMessage("reply", 42)
        }
        val delivery = messages.delivery(ChatDestination.Channel(channel.id))

        val result = delivery.deliver(AgentResponse("Ready.", listOf(attachment)))

        assertEquals(listOf("report.csv"), attemptedUploads)
        assertEquals(listOf("Ready."), sent)
        assertEquals("reply", result.messageId)
    }

    private fun attachment(): ReplyAttachment {
        val path = dir.resolve("report.csv")
        Files.writeString(path, "report")
        return ReplyAttachment(path, "report.csv", "text/csv", 6)
    }
}
