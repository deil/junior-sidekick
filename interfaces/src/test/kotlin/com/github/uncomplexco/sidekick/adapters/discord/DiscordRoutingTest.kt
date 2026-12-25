package com.github.uncomplexco.sidekick.adapters.discord

import com.github.uncomplexco.sidekick.adapters.ChatFileIngestor
import com.github.uncomplexco.sidekick.adapters.discord.DiscordJdaTestGateway.Reaction
import com.github.uncomplexco.sidekick.application.agent.AgentResponse
import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.chat.DiscordBackedChatPlatformAdapter
import com.github.uncomplexco.sidekick.application.chat.IncomingMessage
import com.github.uncomplexco.sidekick.application.chat.PublishedMessage
import com.github.uncomplexco.sidekick.application.runtime.SidekickCoroutineScope
import com.github.uncomplexco.sidekick.application.turn.ReplyAttachment
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.dv8tion.jda.api.entities.Message
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito.mock

class DiscordRoutingTest {
    @TempDir lateinit var dir: Path
    private val scope = SidekickCoroutineScope()
    private val gateway = DiscordJdaTestGateway()
    private val platform =
        DiscordPlatformService(gateway.jda, mock(ChatFileIngestor::class.java), scope)
    private val inputs = mutableListOf<Pair<IncomingMessage, ChatPlatformAdapter>>()
    private val ingress = DiscordIngress(platform) { _, message, chat -> inputs += message to chat }

    @AfterEach fun closeScope() = scope.close()

    @Test
    fun `admitting a guild mention does not create a starter thread`() = runBlocking {
        val parent = gateway.guildChannel("100")
        gateway.createThread(parent, "200", gateway.thread("200"))

        ingress.receive(gateway.guildMention("200", parent).toIncomingMessage())

        assertEquals("200", inputs.single().first.id)
        assertEquals(emptyList(), gateway.createdThreads)
    }

    @Test
    fun `typing and final delivery share a single created starter thread`() = runBlocking {
        val parent = gateway.guildChannel("100")
        val thread = gateway.thread("200")
        val creationStarted = CompletableDeferred<Unit>()
        val releaseCreation = CountDownLatch(1)
        gateway.createThread(parent, "200", thread) {
            creationStarted.complete(Unit)
            check(releaseCreation.await(5, TimeUnit.SECONDS))
        }
        val typing = gateway.typing(thread)
        val posted = RecordingDiscordMessages()
        gateway.send(thread, posted::send)
        ingress.receive(gateway.guildMention("200", parent).toIncomingMessage())
        val (_, chat) = inputs.single()

        chat.turn.lifecycle.begin()
        chat.turn.lifecycle.progress()
        val delivery =
            try {
                withTimeout(5_000) { creationStarted.await() }
                // Run delivery up to its first suspension before releasing thread creation.
                async(start = CoroutineStart.UNDISPATCHED) {
                    chat.turn.delivery.deliver(AgentResponse("Finished"))
                }
            } finally {
                releaseCreation.countDown()
            }
        val (typingChannel, reply) = withTimeout(5_000) { typing.await() to delivery.await() }
        chat.turn.lifecycle.end()

        assertEquals("200", typingChannel)
        assertEquals(listOf("100" to "200"), gateway.createdThreads)
        assertEquals(mapOf("message-1" to "Finished"), posted.messages)
        assertEquals(PublishedMessage("message-1", 1_000), reply)
    }

    @Test
    fun `a guild mention reuses an existing starter thread after eviction`() = runBlocking {
        val parent = gateway.guildChannel("100")
        val thread = gateway.thread("200")
        gateway.registerThread(thread, parent)
        gateway.createThread(parent, "200", thread)
        val posted = RecordingDiscordMessages()
        gateway.send(thread, posted::send)
        val message =
            gateway.guildMention("200", parent, startedThread = thread).toIncomingMessage()
        gateway.evictThread(thread.id)
        ingress.receive(message)
        val (_, chat) = inputs.single()

        val reply = chat.turn.delivery.deliver(AgentResponse("Reused"))

        assertEquals(mapOf("message-1" to "Reused"), posted.messages)
        assertEquals(PublishedMessage("message-1", 1_000), reply)
        assertEquals(emptyList(), gateway.createdThreads)
    }

    @Test
    fun `a guild mention reuses the cached starter thread when the event does not include it`() =
        runBlocking {
            val parent = gateway.guildChannel("100")
            val thread = gateway.thread("200")
            gateway.registerThread(thread, parent)
            gateway.createThread(parent, "200", thread)
            val posted = RecordingDiscordMessages()
            gateway.send(thread, posted::send)
            ingress.receive(gateway.guildMention("200", parent).toIncomingMessage())
            val (_, chat) = inputs.single()

            chat.turn.delivery.deliver(AgentResponse("Reused"))

            assertEquals(mapOf("message-1" to "Reused"), posted.messages)
            assertEquals(emptyList(), gateway.createdThreads)
        }

    @Test
    fun `a reply in an evicted thread finds the active thread without creating a thread`() =
        runBlocking {
            val parent = gateway.guildChannel("100")
            val source = gateway.thread("300")
            gateway.registerThread(source, parent)
            ingress.receive(gateway.event("400", source, "<@999> hello").toIncomingMessage())
            val thread = gateway.thread("300")
            gateway.registerThread(thread, parent)
            gateway.evictThread(thread.id)
            val posted = RecordingDiscordMessages()
            gateway.send(thread, posted::send)
            val (_, chat) = inputs.single()

            val reply = chat.turn.delivery.deliver(AgentResponse("In the same thread"))

            assertEquals(mapOf("message-1" to "In the same thread"), posted.messages)
            assertEquals(PublishedMessage("message-1", 1_000), reply)
            assertEquals(emptyList(), gateway.createdThreads)
        }

    @Test
    fun `a reply in an unavailable thread cannot create a starter thread`() = runBlocking {
        val parent = gateway.guildChannel("100")
        val thread = gateway.thread("300")
        gateway.registerThread(thread, parent)
        gateway.createThread(parent, "400", gateway.thread("400"))
        ingress.receive(gateway.event("400", thread, "<@999> hello").toIncomingMessage())
        gateway.removeThread(thread.id)
        val (_, chat) = inputs.single()

        val error =
            assertFailsWith<IllegalStateException> {
                chat.turn.delivery.deliver(AgentResponse("Could not deliver"))
            }

        assertEquals("Discord thread 300 is not active or visible.", error.message)
        assertEquals(emptyList(), gateway.createdThreads)
    }

    @Test
    fun `a reply to an evicted DM reopens the sender DM and posts without a thread`() =
        runBlocking {
            val source = gateway.dm("100")
            ingress.receive(gateway.event("200", source, "Hello").toIncomingMessage())
            val reopened = gateway.dm("100")
            gateway.allowReopeningDm("500", reopened)
            gateway.evictDm(source.id)
            val posted = RecordingDiscordMessages()
            gateway.send(reopened, posted::send)
            val (_, chat) = inputs.single()

            val reply = chat.turn.delivery.deliver(AgentResponse("Hello in DM"))

            assertEquals(mapOf("message-1" to "Hello in DM"), posted.messages)
            assertEquals(PublishedMessage("message-1", 1_000), reply)
            assertEquals(emptyList(), gateway.createdThreads)
        }

    @Test
    fun `an attachment-only reply uploads in the starter thread and returns the file message`() =
        runBlocking {
            val parent = gateway.guildChannel("100")
            val thread = gateway.thread("200")
            gateway.registerThread(thread, parent)
            val uploads = mutableListOf<String>()
            gateway.upload(thread) {
                uploads += it.name
                DiscordSentMessage("file-message", 2_000)
            }
            val report = Files.writeString(dir.resolve("local.csv"), "test data")
            ingress.receive(
                gateway.guildMention("200", parent, startedThread = thread).toIncomingMessage()
            )
            val (_, chat) = inputs.single()

            val reply =
                chat.turn.delivery.deliver(
                    AgentResponse(
                        "",
                        attachments = listOf(ReplyAttachment(report, "report.csv", "text/csv", 9)),
                    )
                )

            assertEquals(listOf("report.csv"), uploads)
            assertEquals(PublishedMessage("file-message", 2_000), reply)
        }

    @Test
    fun `processing reactions use the original channel of each input`() = runBlocking {
        val parent = gateway.guildChannel("100")
        val thread = gateway.thread("300")
        gateway.registerThread(thread, parent)
        gateway.recordReactions(parent)
        gateway.recordReactions(thread)
        ingress.receive(gateway.guildMention("200", parent).toIncomingMessage())
        ingress.receive(gateway.event("400", thread, "Another message").toIncomingMessage())
        val (first, firstChat) = inputs[0]
        val (second, secondChat) = inputs[1]

        firstChat.turn.lifecycle.markProcessing(first)
        secondChat.turn.lifecycle.markProcessing(second)

        assertEquals(
            listOf(Reaction("100", "200", "👀", true), Reaction("300", "400", "👀", true)),
            gateway.reactions,
        )
    }

    @Test
    fun `two turns in the same thread keep separate messages for the same progress key`() =
        runBlocking {
            val parent = gateway.guildChannel("100")
            val thread = gateway.thread("300")
            gateway.registerThread(thread, parent)
            val posted = RecordingDiscordMessages()
            gateway.send(thread, posted::send)
            gateway.edit(thread, posted::edit)
            ingress.receive(gateway.event("200", thread, "<@999> first").toIncomingMessage())
            ingress.receive(gateway.event("400", thread, "<@999> second").toIncomingMessage())
            val first = inputs[0].second.turn.lifecycle
            val second = inputs[1].second.turn.lifecycle
            first.begin()
            first.reportStatus("First pending", "todos")

            second.begin()
            second.reportStatus("Second pending", "todos")
            first.reportStatus("First complete", "todos")
            first.end()
            second.end()

            assertEquals(
                mapOf("message-1" to "First complete", "message-2" to "Second pending"),
                posted.messages,
            )
            assertEquals(listOf("message-1" to "First complete"), posted.edits)
        }

    @Test
    fun `posting and editing progress suppress mentions on the Discord SDK actions`() =
        runBlocking {
            val parent = gateway.guildChannel("100")
            val thread = gateway.thread("200")
            gateway.registerThread(thread, parent)
            val posted = RecordingDiscordMessages()
            gateway.send(thread, posted::send)
            gateway.edit(thread, posted::edit)
            ingress.receive(
                gateway.guildMention("200", parent, startedThread = thread).toIncomingMessage()
            )
            val lifecycle = inputs.single().second.turn.lifecycle
            lifecycle.begin()

            lifecycle.reportStatus("Pending @everyone", "todos")
            lifecycle.reportStatus("Complete @everyone", "todos")
            lifecycle.end()

            assertEquals(mapOf("message-1" to "Complete @everyone"), posted.messages)
            val suppressed = listOf<Set<Message.MentionType>?>(emptySet())
            assertEquals(suppressed, gateway.sendAllowedMentions)
            assertEquals(suppressed, gateway.editAllowedMentions)
        }

    @Test
    fun `channel history from a thread loads the parent channel`() = runBlocking {
        val parent = gateway.guildChannel("100")
        val thread = gateway.thread("300")
        gateway.registerThread(thread, parent)
        gateway.history(parent, gateway.historyMessage("600", "Parent history"))
        ingress.receive(gateway.event("200", thread, "<@999> hello").toIncomingMessage())
        val chat = inputs.single().second as DiscordBackedChatPlatformAdapter

        val page = chat.loadChannelHistory("100", 10, null)

        assertEquals("100", page.channelId)
        assertEquals(listOf("Parent history"), page.messages.map { it.text })
    }

    @Test
    fun `thread history rejects an unavailable thread`() = runBlocking {
        val parent = gateway.guildChannel("100")
        ingress.receive(gateway.guildMention("200", parent).toIncomingMessage())
        val chat = inputs.single().second as DiscordBackedChatPlatformAdapter

        val error =
            assertFailsWith<IllegalArgumentException> {
                chat.loadThreadHistory("100", "300", 10, null)
            }

        assertEquals("Discord thread 300 is not active or visible.", error.message)
    }

    @Test
    fun `thread history loads a thread under the explicit project channel`() = runBlocking {
        val parent = gateway.guildChannel("100")
        val thread = gateway.thread("300")
        gateway.registerThread(thread, parent)
        gateway.history(thread, gateway.historyMessage("400", "Thread history"))
        ingress.receive(gateway.guildMention("200", parent).toIncomingMessage())
        val chat = inputs.single().second as DiscordBackedChatPlatformAdapter

        val page = chat.loadThreadHistory("100", "300", 10, null)

        assertEquals("100", page.channelId)
        assertEquals("300", page.threadId)
        assertEquals(listOf("Thread history"), page.messages.map { it.text })
    }

    @Test
    fun `thread history rejects a thread under another channel`() = runBlocking {
        val parent = gateway.guildChannel("100")
        val otherParent = gateway.guildChannel("101")
        val thread = gateway.thread("300")
        gateway.registerThread(thread, otherParent)
        gateway.history(thread, gateway.historyMessage("400", "Other channel history"))
        ingress.receive(gateway.guildMention("200", parent).toIncomingMessage())
        val chat = inputs.single().second as DiscordBackedChatPlatformAdapter

        val error =
            assertFailsWith<IllegalArgumentException> {
                chat.loadThreadHistory("100", "300", 10, null)
            }

        assertEquals("Discord thread 300 is not in channel 100.", error.message)
    }

    @Test
    fun `channel history rejects a scope outside the per-message adapter project`() = runBlocking {
        val parent = gateway.guildChannel("100")
        gateway.history(parent, gateway.historyMessage("600", "Parent history"))
        ingress.receive(gateway.guildMention("200", parent).toIncomingMessage())
        val chat = inputs.single().second as DiscordBackedChatPlatformAdapter

        val error =
            assertFailsWith<IllegalArgumentException> { chat.loadChannelHistory("101", 10, null) }

        assertEquals("Discord channel 101 is outside this adapter's project.", error.message)
    }
}
