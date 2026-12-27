package com.github.uncomplexco.sidekick.adapters.discord

import com.github.uncomplexco.sidekick.adapters.ChatFileIngestor
import com.github.uncomplexco.sidekick.adapters.chat.ChatUiRenderer
import com.github.uncomplexco.sidekick.adapters.chat.DefaultTurnFactory
import com.github.uncomplexco.sidekick.adapters.discord.DiscordJdaTestGateway.Reaction
import com.github.uncomplexco.sidekick.application.agent.AgentResponse
import com.github.uncomplexco.sidekick.application.chat.ChatDestination
import com.github.uncomplexco.sidekick.application.chat.ChatMessageEvent
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.ChatPlatformAdapterFactory
import com.github.uncomplexco.sidekick.application.chat.PublishedMessage
import com.github.uncomplexco.sidekick.application.chat.TurnLifecycle
import com.github.uncomplexco.sidekick.application.chat.sourceScope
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
    private val platform = DiscordPlatformService(gateway.jda, mock(ChatFileIngestor::class.java))
    private val renderer = ChatUiRenderer()
    private val messages = DiscordMessages(gateway.jda, scope, renderer)
    private val turns =
        DefaultTurnFactory(
            ChatPlatformAdapterFactory(listOf(platform)),
            scope,
            renderer,
            discord = messages,
        )
    private val inputs = mutableListOf<ChatMessageEvent>()
    private val ingress = DiscordIngress(platform) { inputs += it.event }

    @AfterEach fun closeScope() = scope.close()

    @Test
    fun `admitting a guild mention does not create a starter thread`() = runBlocking {
        val parent = gateway.guildChannel("100")
        gateway.createThread(parent, "200", gateway.thread("200"))

        ingress.receive(gateway.guildMention("200", parent).toIncomingMessage())

        assertEquals("200", inputs.single().message.id)
        assertEquals(emptyList(), gateway.threadCreationAttempts)
        assertEquals(emptyList(), gateway.starterMessageReads)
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
        val turn = turns.interactive(ChatPlatform.DISCORD, inputs.single())

        turn.lifecycle.begin()
        turn.lifecycle.progress()
        val delivery =
            try {
                withTimeout(5_000) { creationStarted.await() }
                // Run delivery up to its first suspension before releasing thread creation.
                async(start = CoroutineStart.UNDISPATCHED) {
                    turn.delivery.deliver(AgentResponse("Finished"))
                }
            } finally {
                releaseCreation.countDown()
            }
        val (typingChannel, reply) = withTimeout(5_000) { typing.await() to delivery.await() }
        turn.lifecycle.end()

        assertEquals("200", typingChannel)
        assertEquals(listOf("100" to "200"), gateway.createdThreads)
        assertEquals(listOf("100" to "200"), gateway.threadCreationAttempts)
        assertEquals(emptyList(), gateway.starterMessageReads)
        assertEquals(mapOf("message-1" to "Finished"), posted.messages)
        assertEquals(PublishedMessage("message-1", 1_000), reply)
    }

    @Test
    fun `typing and final delivery reuse an existing starter thread after eviction`() =
        runBlocking {
            val parent = gateway.guildChannel("100")
            val thread = gateway.thread("200")
            val creationStarted = CompletableDeferred<Unit>()
            val releaseCreation = CountDownLatch(1)
            gateway.registerStarterThread(thread, parent)
            gateway.createThread(parent, "200", thread) {
                creationStarted.complete(Unit)
                check(releaseCreation.await(5, TimeUnit.SECONDS))
            }
            val typing = gateway.typing(thread)
            val posted = RecordingDiscordMessages()
            gateway.send(thread, posted::send)
            gateway.evictThread(thread.id)
            ingress.receive(gateway.guildMention("200", parent).toIncomingMessage())
            val turn = turns.interactive(ChatPlatform.DISCORD, inputs.single())

            turn.lifecycle.begin()
            turn.lifecycle.progress()
            val delivery =
                try {
                    withTimeout(5_000) { creationStarted.await() }
                    async(start = CoroutineStart.UNDISPATCHED) {
                        turn.delivery.deliver(AgentResponse("Reused"))
                    }
                } finally {
                    releaseCreation.countDown()
                }
            val (typingChannel, reply) = withTimeout(5_000) { typing.await() to delivery.await() }
            turn.lifecycle.end()

            assertEquals("200", typingChannel)
            assertEquals(mapOf("message-1" to "Reused"), posted.messages)
            assertEquals(PublishedMessage("message-1", 1_000), reply)
            assertEquals(listOf("100" to "200"), gateway.threadCreationAttempts)
            assertEquals(emptyList(), gateway.createdThreads)
            assertEquals(emptyList(), gateway.starterMessageReads)
        }

    @Test
    fun `automation delivers directly to the guild channel`() = runBlocking {
        val channel = gateway.guildChannel("100")
        val posted = RecordingDiscordMessages()
        gateway.send(channel, posted::send)
        val turn =
            turns.automation(
                ChatPlatform.DISCORD,
                ChatDestination.Channel(channel.id),
                mock(TurnLifecycle::class.java),
            )

        val reply = turn.delivery.deliver(AgentResponse("Scheduled"))

        assertEquals(mapOf("message-1" to "Scheduled"), posted.messages)
        assertEquals(PublishedMessage("message-1", 1_000), reply)
        assertEquals(emptyList(), gateway.threadCreationAttempts)
    }

    @Test
    fun `a guild mention reuses the cached starter thread when the event does not include it`() =
        runBlocking {
            val parent = gateway.guildChannel("100")
            val thread = gateway.thread("200")
            gateway.registerStarterThread(thread, parent)
            gateway.createThread(parent, "200", thread)
            val posted = RecordingDiscordMessages()
            gateway.send(thread, posted::send)
            ingress.receive(gateway.guildMention("200", parent).toIncomingMessage())
            val delivery = turns.replyDelivery(ChatPlatform.DISCORD, inputs.single())

            delivery.deliver(AgentResponse("Reused"))

            assertEquals(mapOf("message-1" to "Reused"), posted.messages)
            assertEquals(emptyList(), gateway.threadCreationAttempts)
            assertEquals(emptyList(), gateway.starterMessageReads)
        }

    @Test
    fun `unavailable starter thread rejects delivery after a best-effort progress update`() =
        runBlocking {
            val parent = gateway.guildChannel("100")
            val thread = gateway.thread("200")
            gateway.registerStarterThread(thread, parent)
            gateway.createThread(parent, "200", thread)
            gateway.removeThread(thread.id)
            ingress.receive(gateway.guildMention("200", parent).toIncomingMessage())
            val turn = turns.interactive(ChatPlatform.DISCORD, inputs.single())
            turn.lifecycle.begin()
            turn.lifecycle.reportStatus("Still working")

            val error =
                assertFailsWith<IllegalArgumentException> {
                    turn.delivery.deliver(AgentResponse("Could not deliver"))
                }
            turn.lifecycle.end()

            assertEquals("Discord thread 200 is not active or visible.", error.message)
            assertEquals(listOf("100" to "200"), gateway.threadCreationAttempts)
            assertEquals(emptyList(), gateway.createdThreads)
            assertEquals(emptyList(), gateway.starterMessageReads)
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
            val delivery = turns.replyDelivery(ChatPlatform.DISCORD, inputs.single())

            val reply = delivery.deliver(AgentResponse("In the same thread"))

            assertEquals(mapOf("message-1" to "In the same thread"), posted.messages)
            assertEquals(PublishedMessage("message-1", 1_000), reply)
            assertEquals(emptyList(), gateway.threadCreationAttempts)
        }

    @Test
    fun `a reply in an unavailable thread cannot create a starter thread`() = runBlocking {
        val parent = gateway.guildChannel("100")
        val thread = gateway.thread("300")
        gateway.registerThread(thread, parent)
        gateway.createThread(parent, "400", gateway.thread("400"))
        ingress.receive(gateway.event("400", thread, "<@999> hello").toIncomingMessage())
        gateway.removeThread(thread.id)
        val delivery = turns.replyDelivery(ChatPlatform.DISCORD, inputs.single())

        val error =
            assertFailsWith<IllegalArgumentException> {
                delivery.deliver(AgentResponse("Could not deliver"))
            }

        assertEquals("Discord thread 300 is not active or visible.", error.message)
        assertEquals(emptyList(), gateway.threadCreationAttempts)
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
            val delivery = turns.replyDelivery(ChatPlatform.DISCORD, inputs.single())

            val reply = delivery.deliver(AgentResponse("Hello in DM"))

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
            ingress.receive(gateway.guildMention("200", parent).toIncomingMessage())
            val delivery = turns.replyDelivery(ChatPlatform.DISCORD, inputs.single())

            val reply =
                delivery.deliver(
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
        val (first, second) = inputs
        val lifecycle = turns.interactive(ChatPlatform.DISCORD, first).lifecycle

        lifecycle.markProcessing(first)
        lifecycle.markProcessing(second)
        lifecycle.markCompleted(first)
        lifecycle.markCompleted(second)

        assertEquals(
            listOf(
                Reaction("100", "200", "👀", true),
                Reaction("300", "400", "👀", true),
                Reaction("100", "200", "👀", false),
                Reaction("100", "200", "✅", true),
                Reaction("300", "400", "👀", false),
                Reaction("300", "400", "✅", true),
            ),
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
            val first = turns.interactive(ChatPlatform.DISCORD, inputs[0]).lifecycle
            val second = turns.interactive(ChatPlatform.DISCORD, inputs[1]).lifecycle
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
            ingress.receive(gateway.guildMention("200", parent).toIncomingMessage())
            val lifecycle = turns.interactive(ChatPlatform.DISCORD, inputs.single()).lifecycle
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

        val page =
            platform.loadChannelHistory(inputs.single().sourceScope(ChatPlatform.DISCORD), 10, null)

        assertEquals("100", page.channelId)
        assertEquals(listOf("Parent history"), page.messages.map { it.text })
    }

    @Test
    fun `thread history rejects an unavailable thread`() = runBlocking {
        val parent = gateway.guildChannel("100")
        ingress.receive(gateway.guildMention("200", parent).toIncomingMessage())

        val error =
            assertFailsWith<IllegalArgumentException> {
                platform.loadThreadHistory(
                    inputs.single().sourceScope(ChatPlatform.DISCORD),
                    "300",
                    10,
                    null,
                )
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

        val page =
            platform.loadThreadHistory(
                inputs.single().sourceScope(ChatPlatform.DISCORD),
                "300",
                10,
                null,
            )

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

        val error =
            assertFailsWith<IllegalArgumentException> {
                platform.loadThreadHistory(
                    inputs.single().sourceScope(ChatPlatform.DISCORD),
                    "300",
                    10,
                    null,
                )
            }

        assertEquals("Discord thread 300 is not in channel 100.", error.message)
    }

    @Test
    fun `channel history reopens the starter sender DM after cache eviction`() = runBlocking {
        val source = gateway.dm("100")
        ingress.receive(gateway.event("200", source, "Hello").toIncomingMessage())
        val reopened = gateway.dm("100")
        gateway.allowReopeningDm("500", reopened)
        gateway.evictDm("100")
        gateway.history(reopened, gateway.historyMessage("600", "DM history"))

        val page =
            platform.loadChannelHistory(inputs.single().sourceScope(ChatPlatform.DISCORD), 10, null)

        assertEquals("100", page.channelId)
        assertEquals(listOf("DM history"), page.messages.map { it.text })
    }
}
