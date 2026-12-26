package com.github.uncomplexco.sidekick.adapters.slack

import com.github.uncomplexco.sidekick.adapters.files.FilesystemConversationStateStore
import com.github.uncomplexco.sidekick.application.agent.AgentConfig
import com.github.uncomplexco.sidekick.application.agent.AgentResponse
import com.github.uncomplexco.sidekick.application.agent.AgentTurnExecutor
import com.github.uncomplexco.sidekick.application.agent.TurnExecutionResult
import com.github.uncomplexco.sidekick.application.chat.ChannelKind
import com.github.uncomplexco.sidekick.application.chat.ChatConversationId
import com.github.uncomplexco.sidekick.application.chat.ChatPlatform
import com.github.uncomplexco.sidekick.application.chat.Inbox
import com.github.uncomplexco.sidekick.application.chat.IncomingChatFile
import com.github.uncomplexco.sidekick.application.chat.IncomingMessageType
import com.github.uncomplexco.sidekick.application.context.ProjectContexts
import com.github.uncomplexco.sidekick.application.context.SessionContextCompactor
import com.github.uncomplexco.sidekick.application.conversation.ConversationId
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.conversation.SessionManager
import com.github.uncomplexco.sidekick.application.conversation.SessionMessageRole
import com.github.uncomplexco.sidekick.application.core.ProjectType
import com.github.uncomplexco.sidekick.application.core.SubscriptionSource
import com.github.uncomplexco.sidekick.application.stats.AgentStats
import com.github.uncomplexco.sidekick.application.stats.AgentUsageStats
import com.github.uncomplexco.sidekick.application.tools.todos.TodoTool
import com.github.uncomplexco.sidekick.application.turn.DeterministicParticipationClassifier
import com.github.uncomplexco.sidekick.application.turn.TurnCoordinator
import com.github.uncomplexco.sidekick.application.turn.TurnParticipation
import com.github.uncomplexco.sidekick.application.turn.TurnTrigger
import com.github.uncomplexco.sidekick.testing.StubSkillsCatalog
import com.github.uncomplexco.sidekick.testing.chatEvent
import com.github.uncomplexco.sidekick.testing.virtualPathsFactory
import com.slack.api.bolt.response.Response
import com.slack.api.methods.response.conversations.ConversationsInfoResponse
import com.slack.api.methods.response.conversations.ConversationsRepliesResponse
import com.slack.api.model.Conversation
import com.slack.api.model.Message
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

class SlackIngressRoutingTest {
    @TempDir lateinit var dir: Path

    @ParameterizedTest(name = "root DM replies without fetching history for {0}")
    @CsvSource("Help me draft a reply", "<@USIDEKICK> unsubscribe")
    fun `root DM text admits an assistant message without fetching history`(text: String) {
        val history = CompletableDeferred<List<Pair<String, String>>>()
        val ts = "1700000021.000"
        respondingSlack(history).use { slack ->
            val ack = slack.publishMessage("D300", ts, text, channelType = "im")
            slack.awaitQueueIdle()

            assertEquals(200, ack.statusCode)
            assertAssistantDm(slack, "D300", ts, null, ts)
            assertEquals(text, slack.dispatched.single().messages.single().text)
            assertEquals(emptyList(), slack.dispatched.single().messages.single().files)
            assertEquals(emptyList(), slack.slack.threadReplyCalls)
            assertEquals(emptyList(), runBlocking { withTimeout(5_000) { history.await() } })
        }
    }

    @Test
    fun `threaded DM supplies Slack history and reacts to the incoming reply`() {
        val history = CompletableDeferred<List<Pair<String, String>>>()
        val root = "1700000020.000"
        val ts = "1700000021.000"
        respondingSlack(history).use { slack ->
            val earlier =
                Message().apply {
                    this.ts = root
                    user = "U_ALICE"
                    text = "Earlier Slack message"
                }
            slack.slack.threadReplies = { request ->
                ConversationsRepliesResponse().apply {
                    isOk = true
                    // Bolt looks up Assistant metadata for the same channel and root.
                    messages = if (request.isIncludeAllMetadata) emptyList() else listOf(earlier)
                }
            }

            val ack = slack.publishAssistantMessage("D300", root, ts, "unsubscribe")
            slack.awaitQueueIdle()

            assertEquals(200, ack.statusCode)
            assertAssistantDm(slack, "D300", ts, root, root)
            assertEquals("unsubscribe", slack.dispatched.single().messages.single().text)
            assertEquals(emptyList(), slack.dispatched.single().messages.single().files)
            val (metadataCalls, historyCalls) =
                slack.slack.threadReplyCalls.partition {
                    it.isIncludeAllMetadata
                }
            assertTrue(metadataCalls.any { it.channel == "D300" && it.ts == root })
            assertEquals(setOf("D300" to root), historyCalls.map { it.channel to it.ts }.toSet())
            assertEquals(
                listOf(root to "Earlier Slack message"),
                runBlocking { withTimeout(5_000) { history.await() } },
            )
            assertEquals(
                listOf(
                    SlackActivityApi.ReactionCall(true, "D300", ts, "eyes"),
                    SlackActivityApi.ReactionCall(false, "D300", ts, "eyes"),
                    SlackActivityApi.ReactionCall(true, "D300", ts, "white_check_mark"),
                ),
                slack.slack.reactions,
            )
        }
    }

    @Test
    fun `a skipped root DM is recorded without starting processing or posting`() {
        val coordinator = slackTurnCoordinator { _, _, _ -> error("No agent call expected") }
        val ts = "1700000021.000"
        SlackSubsystemHarness(dir) { conversation, batch, chat, inbox ->
                coordinator.run(TurnTrigger.Incoming(conversation, batch, chat), inbox)
            }
            .use { slack ->
                val ack = slack.publishMessage("D300", ts, "Thanks!", channelType = "im")
                slack.awaitQueueIdle()

                val store = FilesystemConversationStateStore(agentConfig(), ChatPlatform.SLACK)
                val saved = store.load(ConversationId("D300", ts)).messages.single()
                assertEquals(200, ack.statusCode)
                assertEquals("ACKNOWLEDGMENT", saved.skippedReason)
                assertTrue(slack.slack.calls.none { it.request.status == "processing" })
                assertEquals(emptyList(), slack.slack.reactions)
                assertEquals(emptyList(), slack.replies)
            }
    }

    @ParameterizedTest(name = "DM file share thread_ts={0} replies once in {1} for text {2}")
    @CsvSource(
        ",1700000022.000,''",
        ",1700000022.000,<@USIDEKICK> unsubscribe",
        "1700000020.000,1700000020.000,''",
    )
    fun `DM file share admits the file and replies under the expected root`(
        threadTs: String?,
        replyThread: String,
        text: String,
    ) {
        SlackSubsystemHarness(dir) { _, events, chat, _ ->
                chat.openTurn(events.first().chatEvent()).delivery.deliver(AgentResponse("Answer"))
            }
            .use { slack ->
                val ts = "1700000022.000"
                val ack =
                    slack.publishFileShare(
                        "D300",
                        ts,
                        text,
                        "F_DM",
                        threadTs = threadTs,
                        channelType = "im",
                    )
                slack.awaitQueueIdle()

                assertEquals(200, ack.statusCode)
                assertAssistantDm(slack, "D300", ts, threadTs, replyThread)
                assertEquals(text, slack.dispatched.single().messages.single().text)
                assertEquals(
                    listOf(
                        IncomingChatFile(
                            id = "F_DM",
                            name = "F_DM.txt",
                            mimetype = "text/plain",
                            filetype = "text",
                            urlPrivateDownload = "https://files.slack.com/F_DM",
                            permalink = "https://slack.example/F_DM",
                            localPath = null,
                        )
                    ),
                    slack.dispatched.single().messages.single().files,
                )
            }
    }

    @ParameterizedTest(name = "DM file share missing {0} still admits its text and valid file")
    @CsvSource(
        """name, '{"permalink":"https://slack.example/F_INCOMPLETE"}'""",
        """permalink, '{"name":"incomplete.txt"}'""",
    )
    fun `DM file share with incomplete metadata is acknowledged and admitted`(
        @Suppress("UNUSED_PARAMETER") missingField: String,
        metadata: String,
    ) {
        SlackSubsystemHarness(dir).use { slack ->
            val ts = "1700000022.000"
            val incompleteFile =
                """{"id":"F_INCOMPLETE","url_private_download":"https://files.slack.com/F_INCOMPLETE",""" +
                    metadata.removePrefix("{")
            val ack =
                slack.publishRawEvent(
                    """{"type":"message","subtype":"file_share","channel":"D300","channel_type":"im",
                        |"ts":"$ts","user":"U_ALICE","text":"Read the attached file",
                        |"files":[$incompleteFile,{"id":"F_VALID","name":"valid.txt",
                        |"permalink":"https://slack.example/F_VALID",
                        |"url_private_download":"https://files.slack.com/F_VALID"}]}"""
                        .trimMargin()
                )
            slack.awaitQueueIdle()

            assertEquals(200, ack.statusCode)
            assertEquals(listOf(ts), slack.enqueuedMessageIds)
            val admitted = slack.dispatched.single().messages.single()
            assertEquals("Read the attached file", admitted.text)
            assertEquals(listOf("F_VALID"), admitted.files.map { it.id })
        }
    }

    @ParameterizedTest(name = "DM text redelivery thread_ts={0} keeps one reply in {1}")
    @CsvSource(",1700000021.000", "1700000020.000,1700000020.000")
    fun `DM text redelivery is acknowledged without another enqueue or reply`(
        threadTs: String?,
        replyThread: String,
    ) =
        assertDmRetry("1700000021.000", replyThread) { slack ->
            slack.publishMessage(
                "D300",
                "1700000021.000",
                "Help me draft a reply",
                threadTs = threadTs,
                channelType = "im",
            )
        }

    @ParameterizedTest(name = "DM file share redelivery thread_ts={0} keeps one reply in {1}")
    @CsvSource(",1700000022.000", "1700000020.000,1700000020.000")
    fun `DM file share redelivery is acknowledged without another enqueue or reply`(
        threadTs: String?,
        replyThread: String,
    ) =
        assertDmRetry("1700000022.000", replyThread) { slack ->
            slack.publishFileShare(
                "D300",
                "1700000022.000",
                "",
                "F_DM",
                threadTs = threadTs,
                channelType = "im",
            )
        }

    private fun assertDmRetry(
        messageId: String,
        replyThread: String,
        publish: (SlackSubsystemHarness) -> Response,
    ) {
        SlackSubsystemHarness(dir) { _, events, chat, _ ->
                chat.openTurn(events.first().chatEvent()).delivery.deliver(AgentResponse("Answer"))
            }
            .use { slack ->
                val expectedEnqueues = listOf(messageId)
                val expectedReplies = listOf(Triple("D300", replyThread, "Answer"))
                val original = publish(slack)
                slack.awaitQueueIdle()
                assertEquals(200, original.statusCode)
                assertEquals(expectedEnqueues, slack.enqueuedMessageIds)
                assertEquals(
                    expectedReplies,
                    slack.slack.replies.map { Triple(it.channel, it.threadTs, it.text) },
                )

                val retry = publish(slack)
                slack.awaitQueueIdle()

                assertEquals(200, retry.statusCode)
                assertEquals(expectedEnqueues, slack.enqueuedMessageIds)
                assertEquals(
                    expectedReplies,
                    slack.slack.replies.map { Triple(it.channel, it.threadTs, it.text) },
                )
            }
    }

    @Test
    fun `a DM thread reply restores the missing subscription for an existing session`() {
        SlackSubsystemHarness(dir).use { slack ->
            val root = "1700000020.000"
            val uid = "D300:1700000020.000"
            val source = SubscriptionSource("slack:Thread", uid)
            val initial = slack.publishMessage("D300", root, "Start", channelType = "im")
            slack.awaitQueueIdle()
            assertEquals(200, initial.statusCode)
            val existing = assertNotNull(slack.session(uid))
            assertTrue(slack.chatSessions.subscriptions.unsubscribe(uid, source))
            assertEquals(emptySet(), slack.subscribedUids("D300", root))

            val ack = slack.publishAssistantMessage("D300", root, "1700000021.000", "Continue")
            slack.awaitQueueIdle()

            assertEquals(200, ack.statusCode)
            assertEquals(listOf(root, "1700000021.000"), slack.enqueuedMessageIds)
            assertEquals(existing, slack.session(uid))
            assertEquals(setOf(uid), slack.subscribedUids("D300", root))
        }
    }

    @Test
    fun `root DM from a bot is acknowledged without admitting it`() {
        SlackSubsystemHarness(dir).use { slack ->
            val ack =
                slack.publishRawEvent(
                    """{"type":"message","channel":"D300","channel_type":"im",""" +
                        """"ts":"1700000021.000","user":"U_OTHER_BOT","bot_id":"B_OTHER","text":"Hi"}"""
                )
            slack.awaitQueueIdle()

            assertEquals(200, ack.statusCode)
            assertNull(slack.session("D300:1700000021.000"))
            assertEquals(emptyList(), slack.enqueued)
        }
    }

    @Test
    fun `root file share from Sidekick is acknowledged without admitting it`() {
        SlackSubsystemHarness(dir).use { slack ->
            val ack =
                slack.publishFileShare(
                    "D300",
                    "1700000022.000",
                    "",
                    "F_DM",
                    user = "USIDEKICK",
                    channelType = "im",
                )
            slack.awaitQueueIdle()

            assertEquals(200, ack.statusCode)
            assertNull(slack.session("D300:1700000022.000"))
            assertEquals(emptyList(), slack.enqueued)
        }
    }

    @Test
    fun `root file share displayed as a bot is acknowledged without admitting it`() {
        SlackSubsystemHarness(dir).use { slack ->
            val ack =
                slack.publishRawEvent(
                    """{"type":"message","subtype":"file_share","channel":"D300","channel_type":"im",""" +
                        """"ts":"1700000022.000","user":"U_ALICE","display_as_bot":true,"text":"A file",""" +
                        """"files":[{"id":"F_DM","name":"note.txt","url_private_download":"https://files.slack.com/F_DM"}]}"""
                )
            slack.awaitQueueIdle()

            assertEquals(200, ack.statusCode)
            assertNull(slack.session("D300:1700000022.000"))
            assertEquals(emptyList(), slack.enqueued)
        }
    }

    private fun assertAssistantDm(
        slack: SlackSubsystemHarness,
        channel: String,
        ts: String,
        threadTs: String?,
        replyThread: String,
    ) {
        val rawId = ChatConversationId(channel, threadTs)
        val uid = "$channel:$replyThread"
        val project = assertNotNull(slack.project(channel))
        assertEquals(ProjectType.DM, project.type)
        assertEquals(project.id, assertNotNull(slack.session(uid)).projectId)
        assertEquals(setOf(uid), slack.subscribedUids(channel, replyThread))
        assertEquals("u_alice@example.com", slack.user("U_ALICE")?.email)
        val batch = slack.dispatched.single()
        assertEquals(ConversationId(channel, replyThread), batch.conversationId)
        assertEquals(rawId, batch.chatConversationId)
        val message = batch.messages.single()
        assertEquals(ts, message.id)
        assertEquals(IncomingMessageType.ASSISTANT_MESSAGE, message.type)
        assertEquals(MessageAuthor("U_ALICE", "User U_ALICE"), message.sender)
        assertEquals(
            listOf(Triple(channel, replyThread, "Answer")),
            slack.slack.replies.map { Triple(it.channel, it.threadTs, it.text) },
        )
    }

    @Test
    fun `root channel mention creates project, session, subscription, author, and routes to queue`() {
        SlackSubsystemHarness(dir).use { slack ->
            val ack =
                slack.publishAppMention(
                    channel = "C100",
                    ts = "1700000001.000",
                    text = "<@USIDEKICK> deploy status",
                    user = "U_ALICE",
                )
            slack.awaitQueueIdle()

            assertEquals(200, ack.statusCode)
            val project = assertNotNull(slack.project("C100"))
            assertEquals("channel-C100", project.name)
            val session = assertNotNull(slack.session("C100:1700000001.000"))
            assertEquals(project.id, session.projectId)
            assertEquals(
                setOf("C100:1700000001.000"),
                slack.subscribedUids("C100", "1700000001.000"),
            )
            assertEquals("u_alice@example.com", slack.user("U_ALICE")?.email)
            val batch = slack.dispatched.single()
            assertEquals(ConversationId("C100", "1700000001.000"), batch.conversationId)
            assertEquals(ChatConversationId("C100", null), batch.chatConversationId)
            assertEquals(listOf("1700000001.000"), batch.messages.map { it.id })
            assertEquals(
                listOf(IncomingMessageType.EXPLICIT_MENTION),
                batch.messages.map { it.type },
            )
        }
    }

    @Test
    fun `Slack group DM discovery stores a raw root mention under the canonical session UID`() {
        val channel = "G100"
        val root = "1700000001.000"
        SlackSubsystemHarness(dir).use { slack ->
            slack.slack.channelDetails = {
                ConversationsInfoResponse().apply {
                    isOk = true
                    this.channel =
                        Conversation().apply {
                            id = "G100"
                            isMpim = true
                        }
                }
            }

            val ack = slack.publishAppMention(channel, root, "<@USIDEKICK> deploy status")
            slack.awaitQueueIdle()

            assertEquals(200, ack.statusCode)
            assertEquals(ChannelKind.GROUP_DM, assertNotNull(slack.project(channel)).channelKind)
            val entry = slack.enqueued.single()
            assertEquals("G100:1700000001.000", entry.sessionUid)
            assertEquals("chat:Message", entry.type)
            assertEquals("G100", entry.event.channelId)
            assertNull(entry.event.threadId)
            assertEquals("1700000001.000", entry.event.message.id)
            assertEquals(ConversationId(channel, root), slack.dispatched.single().conversationId)
        }
    }

    @Test
    fun `passive thread follow-up continues the existing session and records its author`() {
        SlackSubsystemHarness(dir).use { slack ->
            slack.publishAppMention(
                channel = "C100",
                ts = "1700000001.000",
                text = "<@USIDEKICK> deploy status",
                user = "U_ALICE",
            )
            slack.awaitQueueIdle()
            val originalSession = assertNotNull(slack.session("C100:1700000001.000"))

            slack.publishMessage(
                channel = "C100",
                threadTs = "1700000001.000",
                ts = "1700000002.000",
                text = "and check staging",
                user = "U_BOB",
            )
            slack.awaitQueueIdle()

            assertEquals(originalSession, slack.session("C100:1700000001.000"))
            assertEquals("u_bob@example.com", slack.user("U_BOB")?.email)
            val followUp = slack.dispatched.last()
            assertEquals(ConversationId("C100", "1700000001.000"), followUp.conversationId)
            assertEquals(ChatConversationId("C100", "1700000001.000"), followUp.chatConversationId)
            assertEquals(listOf("1700000002.000"), followUp.messages.map { it.id })
            assertEquals(
                listOf(IncomingMessageType.PASSIVE_MESSAGE),
                followUp.messages.map { it.type },
            )
        }
    }

    @Test
    fun `passive channel root is ignored silently`() {
        SlackSubsystemHarness(dir).use { slack ->
            val ack =
                slack.publishMessage(
                    channel = "C100",
                    ts = "1700000001.000",
                    text = "chatter",
                    user = "U_ALICE",
                )
            slack.awaitQueueIdle()

            assertEquals(200, ack.statusCode)
            assertNull(slack.project("C100"))
            assertNull(slack.session("C100:1700000001.000"))
            assertNull(slack.user("U_ALICE"))
            assertEquals(emptyList(), slack.enqueued)
            assertEquals(emptyList(), slack.dispatched)
            assertEquals(emptyList(), slack.replies)
        }
    }

    @Test
    fun `passive unsubscribe text in an unsubscribed thread is ignored silently`() {
        SlackSubsystemHarness(dir).use { slack ->
            val ack =
                slack.publishMessage(
                    channel = "C100",
                    threadTs = "1700000099.000",
                    ts = "1700000099.001",
                    text = "unsubscribe",
                    user = "U_BOB",
                )
            slack.awaitQueueIdle()

            assertEquals(200, ack.statusCode)
            assertNull(slack.project("C100"))
            assertNull(slack.session("C100:1700000099.000"))
            assertNull(slack.user("U_BOB"))
            assertEquals(emptyList(), slack.enqueued)
            assertEquals(emptyList(), slack.dispatched)
            assertEquals(emptyList(), slack.replies)
        }
    }

    @Test
    fun `passive file share with unsubscribe text queues the file and keeps the route`() {
        SlackSubsystemHarness(dir).use { slack ->
            subscribeToFileShareThread(slack)

            val ack =
                slack.publishFileShare(
                    channel = "C200",
                    threadTs = "1700000010.000",
                    ts = "1700000012.000",
                    text = "unsubscribe",
                    fileId = "F_PASSIVE",
                )
            slack.awaitQueueIdle()

            assertEquals(200, ack.statusCode)
            assertEquals(
                setOf("C200:1700000010.000"),
                slack.subscribedUids("C200", "1700000010.000"),
            )
            assertEquals(emptyList(), slack.replies)
            assertEquals(listOf("1700000011.000", "1700000012.000"), slack.enqueuedMessageIds)
            val fileShare = slack.dispatched.last().messages.single()
            assertEquals("1700000012.000", fileShare.id)
            assertEquals(IncomingMessageType.PASSIVE_MESSAGE, fileShare.type)
            assertEquals(listOf("F_PASSIVE"), fileShare.files.map { it.id })
        }
    }

    @Test
    fun `file share with an explicit unsubscribe mention removes the route and acknowledges`() {
        SlackSubsystemHarness(dir).use { slack ->
            subscribeToFileShareThread(slack)

            val ack =
                slack.publishFileShare(
                    channel = "C200",
                    threadTs = "1700000010.000",
                    ts = "1700000013.000",
                    text = "please <@USIDEKICK> stop replying",
                    fileId = "F_MENTION_UNSUB",
                )
            slack.awaitQueueIdle()

            assertEquals(200, ack.statusCode)
            assertEquals(emptySet(), slack.subscribedUids("C200", "1700000010.000"))
            assertEquals(listOf("Unsubscribed. Mention me to resume"), slack.replies)
            assertEquals(listOf("1700000011.000"), slack.enqueuedMessageIds)
            assertEquals("1700000011.000", slack.dispatched.single().messages.single().id)
        }
    }

    @Test
    fun `ordinary explicit mention in a file share subscribes the thread and queues the file`() {
        SlackSubsystemHarness(dir).use { slack ->
            val ack =
                slack.publishFileShare(
                    channel = "C200",
                    threadTs = "1700000020.000",
                    ts = "1700000021.000",
                    text = "please <@USIDEKICK> inspect this",
                    fileId = "F_MENTION_WORK",
                )
            slack.awaitQueueIdle()

            assertEquals(200, ack.statusCode)
            assertEquals(
                setOf("C200:1700000020.000"),
                slack.subscribedUids("C200", "1700000020.000"),
            )
            assertEquals(emptyList(), slack.replies)
            assertEquals(listOf("1700000021.000"), slack.enqueuedMessageIds)
            val mentionFile = slack.dispatched.single().messages.single()
            assertEquals(IncomingMessageType.EXPLICIT_MENTION, mentionFile.type)
            assertEquals(listOf("F_MENTION_WORK"), mentionFile.files.map { it.id })
        }
    }

    @Test
    fun `duplicate app mention delivery is acknowledged twice and queues one message`() {
        SlackSubsystemHarness(dir).use { slack ->
            fun publishMention() =
                slack.publishAppMention(
                    channel = "C100",
                    ts = "1700000001.000",
                    text = "<@USIDEKICK> deploy status",
                )

            val firstAck = publishMention()
            val duplicateAck = publishMention()
            slack.awaitQueueIdle()

            assertEquals(listOf(200, 200), listOf(firstAck.statusCode, duplicateAck.statusCode))
            assertEquals(listOf("1700000001.000"), slack.enqueuedMessageIds)
            assertEquals("1700000001.000", slack.dispatched.single().messages.single().id)
        }
    }

    @Test
    fun `channel discovery failure acknowledges the mention without creating a route or queuing work`() {
        SlackSubsystemHarness(dir).use { slack ->
            slack.slack.channelDetails = {
                ConversationsInfoResponse().apply {
                    isOk = false
                    error = "channel_not_found"
                }
            }

            val ack =
                slack.publishAppMention(
                    channel = "C100",
                    ts = "1700000001.000",
                    text = "<@USIDEKICK> deploy status",
                    user = "U_ALICE",
                )
            slack.awaitQueueIdle()

            assertEquals(200, ack.statusCode)
            assertEquals(listOf("C100"), slack.slack.requestedChannels)
            assertNull(slack.project("C100"))
            assertNull(slack.session("C100:1700000001.000"))
            assertEquals(emptySet(), slack.subscribedUids("C100", "1700000001.000"))
            assertNull(slack.user("U_ALICE"))
            assertEquals(emptyList(), slack.enqueued)
            assertEquals(emptyList(), slack.dispatched)
            assertEquals(emptyList(), slack.replies)
        }
    }

    @Test
    fun `assistant DM messages with unsubscribe text stay subscribed and route normally`() {
        SlackSubsystemHarness(dir).use { slack ->
            slack.publishAssistantMessage(
                channel = "D300",
                threadTs = "1700000020.000",
                ts = "1700000021.000",
                text = "stop replying",
                user = "U_ALICE",
            )
            slack.publishAssistantFileShare(
                channel = "D300",
                threadTs = "1700000020.000",
                ts = "1700000022.000",
                text = "<@USIDEKICK> unsubscribe",
                fileId = "F_DM",
                user = "U_ALICE",
            )
            slack.awaitQueueIdle()

            assertEquals(ProjectType.DM, slack.project("D300")?.type)
            assertEquals(
                setOf("D300:1700000020.000"),
                slack.subscribedUids("D300", "1700000020.000"),
            )
            assertEquals(emptyList(), slack.replies)
            assertEquals(listOf("1700000021.000", "1700000022.000"), slack.enqueuedMessageIds)
            assertEquals(
                listOf(
                    IncomingMessageType.ASSISTANT_MESSAGE,
                    IncomingMessageType.ASSISTANT_MESSAGE,
                ),
                slack.enqueued.map { it.event.message.type },
            )
            assertEquals(listOf("F_DM"), slack.enqueued.last().event.message.files.map { it.id })
        }
    }

    @Test
    fun `thread reply steers the active root mention without starting another turn`() {
        val started = CompletableDeferred<Unit>()
        val allowDrain = CompletableDeferred<Unit>()
        val steered = CompletableDeferred<List<String>>()
        val coordinator = slackTurnCoordinator { _, _, steering ->
            check(started.complete(Unit)) { "Unexpected second turn" }
            allowDrain.await()
            steered.complete(checkNotNull(steering.drain()).input.map { it.id })
            TurnExecutionResult.Completed(
                AgentResponse("Answer"),
                AgentStats("normal", AgentUsageStats()),
            )
        }
        SlackSubsystemHarness(dir) { conversation, events, chat, inbox ->
                coordinator.run(TurnTrigger.Incoming(conversation, events, chat), inbox)
            }
            .use { slack ->
                val root = "1700000025.000"
                val reply = "1700000026.000"
                val mentionAck = slack.publishAppMention("C400", root, "<@USIDEKICK> start")
                await(started)

                val replyAck = slack.publishMessage("C400", reply, "clarification", threadTs = root)
                slack.awaitFifo()
                allowDrain.complete(Unit)
                slack.awaitQueueIdle()

                assertEquals(listOf(200, 200), listOf(mentionAck.statusCode, replyAck.statusCode))
                assertEquals(
                    listOf(root, reply),
                    runBlocking { withTimeout(5_000) { steered.await() } },
                )
                val batch = slack.dispatched.single()
                assertEquals(ConversationId("C400", root), batch.conversationId)
                assertEquals(ChatConversationId("C400"), batch.chatConversationId)
                assertEquals(listOf(root), batch.messages.map { it.id })
                val answer = slack.slack.replies.single()
                assertEquals(
                    Triple("C400", root, "Answer"),
                    Triple(answer.channel, answer.threadTs, answer.text),
                )
                assertEquals(
                    listOf(
                        SlackActivityApi.ReactionCall(true, "C400", root, "eyes"),
                        SlackActivityApi.ReactionCall(true, "C400", reply, "eyes"),
                        SlackActivityApi.ReactionCall(false, "C400", root, "eyes"),
                        SlackActivityApi.ReactionCall(true, "C400", root, "white_check_mark"),
                        SlackActivityApi.ReactionCall(false, "C400", reply, "eyes"),
                        SlackActivityApi.ReactionCall(true, "C400", reply, "white_check_mark"),
                    ),
                    slack.slack.reactions,
                )
            }
    }

    @Test
    fun `passive bare unsubscribe and don't reply during an active turn steer normally and keep the route`() {
        val steering = SteeringScript()
        SlackSubsystemHarness(dir) { session, _, _, inbox ->
                steering.runBatch(inbox, session.lockKey())
            }
            .use { slack ->
                slack.publishAppMention(
                    channel = "C400",
                    threadTs = "1700000030.000",
                    ts = "1700000031.000",
                    text = "<@USIDEKICK> start",
                )
                await(steering.turnStarted)

                slack.publishMessage(
                    channel = "C400",
                    threadTs = "1700000030.000",
                    ts = "1700000032.000",
                    text = "unsubscribe",
                )
                slack.publishMessage(
                    channel = "C400",
                    threadTs = "1700000030.000",
                    ts = "1700000033.000",
                    text = "don't reply",
                )
                slack.awaitFifo()
                val routeDuringSteering = slack.subscribedUids("C400", "1700000030.000")

                steering.allowDrain.complete(Unit)
                slack.awaitQueueIdle()

                slack.publishMessage(
                    channel = "C400",
                    threadTs = "1700000030.000",
                    ts = "1700000034.000",
                    text = "still listening",
                )
                slack.awaitQueueIdle()

                assertEquals(setOf("C400:1700000030.000"), routeDuringSteering)
                assertEquals(
                    setOf("C400:1700000030.000"),
                    slack.subscribedUids("C400", "1700000030.000"),
                )
                assertEquals(listOf("1700000032.000", "1700000033.000"), steering.steeredIds)
                assertEquals(
                    listOf(listOf("1700000031.000"), listOf("1700000034.000")),
                    slack.dispatched.map { it.messages.map { msg -> msg.id } },
                )
                assertEquals(emptyList(), slack.replies)
            }
    }

    @Test
    fun `explicit non-leading unsubscribe while work is pending removes link immediately, keeps prior work, ignores follow-ups, and mention resumes same session`() {
        val steering = SteeringScript()
        SlackSubsystemHarness(dir) { session, _, _, inbox ->
                steering.runBatch(inbox, session.lockKey())
            }
            .use { slack ->
                slack.publishAppMention(
                    channel = "C500",
                    threadTs = "1700000040.000",
                    ts = "1700000041.000",
                    text = "<@USIDEKICK> start",
                )
                await(steering.turnStarted)
                val originalSession = assertNotNull(slack.session("C500:1700000040.000"))

                slack.publishMessage(
                    channel = "C500",
                    threadTs = "1700000040.000",
                    ts = "1700000042.000",
                    text = "accepted before unsub",
                )
                slack.publishAppMention(
                    channel = "C500",
                    threadTs = "1700000040.000",
                    ts = "1700000043.000",
                    text = "hey please <@USIDEKICK> unsubscribe",
                )
                slack.awaitFifo()
                val routeRightAfterUnsub = slack.subscribedUids("C500", "1700000040.000")
                val repliesRightAfterUnsub = slack.replies

                slack.publishMessage(
                    channel = "C500",
                    threadTs = "1700000040.000",
                    ts = "1700000044.000",
                    text = "ignored after unsub",
                )
                slack.awaitFifo()

                steering.allowDrain.complete(Unit)
                slack.awaitQueueIdle()

                slack.publishAppMention(
                    channel = "C500",
                    threadTs = "1700000040.000",
                    ts = "1700000045.000",
                    text = "<@USIDEKICK> resume",
                )
                slack.awaitQueueIdle()

                assertEquals(emptySet(), routeRightAfterUnsub)
                assertEquals(listOf("Unsubscribed. Mention me to resume"), repliesRightAfterUnsub)
                assertEquals(listOf("1700000042.000"), steering.steeredIds)
                assertEquals(originalSession, slack.session("C500:1700000040.000"))
                assertEquals(
                    setOf("C500:1700000040.000"),
                    slack.subscribedUids("C500", "1700000040.000"),
                )
                assertEquals(
                    listOf("1700000041.000", "1700000042.000", "1700000045.000"),
                    slack.enqueuedMessageIds,
                )
                assertEquals(
                    listOf(listOf("1700000041.000"), listOf("1700000045.000")),
                    slack.dispatched.map { it.messages.map { msg -> msg.id } },
                )
            }
    }

    @Test
    fun `native Stop after unsubscribe stops the same thread and discards its pending input`() {
        val channel = "C500"
        val root = "1700000040.000"
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val coordinator = slackTurnCoordinator { _, _, steering ->
            started.complete(Unit)
            finish.await()
            check(steering.stopRequested())
            TurnExecutionResult.Stopped(AgentStats("normal", AgentUsageStats()))
        }
        SlackSubsystemHarness(dir) { conversation, batch, chat, inbox ->
                coordinator.run(TurnTrigger.Incoming(conversation, batch, chat), inbox)
            }
            .use { slack ->
                slack.publishAppMention(channel, root, "<@USIDEKICK> start")
                await(started)
                val originalSession = assertNotNull(slack.session("C500:1700000040.000"))
                slack.publishMessage(
                    channel,
                    "1700000041.000",
                    "queued before Stop",
                    threadTs = root,
                )
                slack.publishAppMention(
                    channel,
                    "1700000042.000",
                    "<@USIDEKICK> unsubscribe",
                    threadTs = root,
                )
                slack.awaitFifo()

                val ack = slack.publishStop(channel, root, "1700000043.000")
                slack.awaitFifo()
                finish.complete(Unit)
                slack.awaitQueueIdle()

                assertEquals(200, ack.statusCode)
                assertEquals(emptySet(), slack.subscribedUids(channel, root))
                assertEquals(originalSession, slack.session("C500:1700000040.000"))
                assertEquals(listOf(root, "1700000041.000"), slack.enqueuedMessageIds)
                assertEquals(listOf(root), slack.dispatched.single().messages.map { it.id })
                assertEquals(
                    listOf("Unsubscribed. Mention me to resume", "🫡 Stop received. Tools down."),
                    slack.replies,
                )
                assertEquals(listOf(root, root), slack.slack.replies.map { it.threadTs })
                val store = FilesystemConversationStateStore(agentConfig(), ChatPlatform.SLACK)
                val messages = store.load(ConversationId(channel, root)).messages
                val input = messages.single { it.role == SessionMessageRole.USER }
                assertEquals(root to "USER_STOPPED", input.id to input.skippedReason)
                val confirmation = messages.single { it.role == SessionMessageRole.ASSISTANT }
                assertEquals("🫡 Stop received. Tools down.", confirmation.text)
            }
    }

    @ParameterizedTest(name = "Incomplete Stop target: {0}")
    @ValueSource(strings = [""""channel":"C500"""", """"thread_ts":"1700000040.000""""])
    fun `native Stop with an incomplete target ACKs without interrupting the turn`(
        targetField: String
    ) {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Boolean>()
        val allowCheck = CompletableDeferred<Unit>()
        SlackSubsystemHarness(dir) { session, _, _, inbox ->
                started.complete(Unit)
                allowCheck.await()
                finish.complete(inbox.stopRequested(session.lockKey()))
            }
            .use { slack ->
                slack.publishAppMention("C500", "1700000040.000", "<@USIDEKICK> start")
                await(started)

                val ack =
                    slack.publishRawEvent(
                        """{"type":"agent_session_stopped",$targetField,"event_ts":"1700000041.000","user":"U_ALICE"}"""
                    )
                slack.awaitFifo()
                allowCheck.complete(Unit)
                slack.awaitQueueIdle()

                assertEquals(200, ack.statusCode)
                assertEquals(false, runBlocking { withTimeout(5_000) { finish.await() } })
            }
    }

    @Test
    fun `explicit unsubscribe without an existing link still acknowledges with no project, session, user, or queue entry`() {
        SlackSubsystemHarness(dir).use { slack ->
            val ack =
                slack.publishAppMention(
                    channel = "C600",
                    ts = "1700000051.000",
                    text = "<@USIDEKICK> unsubscribe",
                    user = "U_NEW",
                )
            slack.awaitQueueIdle()

            assertEquals(200, ack.statusCode)
            val reply = slack.slack.replies.single()
            assertEquals("Unsubscribed. Mention me to resume", reply.text)
            assertEquals("C600", reply.channel)
            assertEquals("1700000051.000", reply.threadTs)
            assertEquals(emptyList(), slack.slack.calls)
            assertNull(slack.project("C600"))
            assertNull(slack.session("C600:1700000051.000"))
            assertEquals(emptySet(), slack.subscribedUids("C600", "1700000051.000"))
            assertNull(slack.user("U_NEW"))
            assertEquals(emptyList(), slack.enqueued)
            assertEquals(emptyList(), slack.dispatched)
        }
    }

    @Test
    fun `Todo uses the active Slack turn and publishes progress in the reply thread`() {
        val coordinator = slackTurnCoordinator { _, output, _ ->
            TodoTool(output.lifecycle)
                .execute(
                    TodoTool.Args(
                        "Review the change",
                        listOf(
                            TodoTool.Item(
                                "Inspect the diff",
                                TodoTool.Status.COMPLETED,
                                TodoTool.Priority.HIGH,
                            )
                        ),
                    )
                )
            TurnExecutionResult.Completed(
                AgentResponse("Review complete"),
                AgentStats("normal", AgentUsageStats()),
            )
        }
        SlackSubsystemHarness(dir) { conversation, batch, chat, inbox ->
                coordinator.run(TurnTrigger.Incoming(conversation, batch, chat), inbox)
            }
            .use { slack ->
                slack.publishAppMention(
                    channel = "C123",
                    ts = "1700000021.000",
                    text = "<@USIDEKICK> Review the change",
                )
                slack.awaitQueueIdle()

                val (progress, reply) = slack.slack.replies
                assertTrue(progress.text.contains("Inspect the diff"))
                assertTrue(reply.text.startsWith("Review complete"))
                assertEquals(listOf("C123", "C123"), slack.slack.replies.map { it.channel })
                assertEquals(
                    listOf("1700000021.000", "1700000021.000"),
                    slack.slack.replies.map { it.threadTs },
                )
            }
    }

    private fun subscribeToFileShareThread(slack: SlackSubsystemHarness) {
        slack.publishAppMention(
            channel = "C200",
            threadTs = "1700000010.000",
            ts = "1700000011.000",
            text = "<@USIDEKICK> start",
        )
        slack.awaitQueueIdle()
        assertEquals(setOf("C200:1700000010.000"), slack.subscribedUids("C200", "1700000010.000"))
    }

    private fun agentConfig() =
        AgentConfig("Sidekick", dir.resolve("state").toString(), dir.toString()).apply {
            botUsername = "USIDEKICK"
        }

    private fun respondingSlack(
        history: CompletableDeferred<List<Pair<String, String>>>
    ): SlackSubsystemHarness {
        val coordinator = slackTurnCoordinator { turn, _, _ ->
            history.complete(turn.context.conversation.history.messages.map { it.id to it.text })
            TurnExecutionResult.Completed(
                AgentResponse("Answer"),
                AgentStats("normal", AgentUsageStats()),
            )
        }
        return SlackSubsystemHarness(dir) { conversation, batch, chat, inbox ->
            coordinator.run(TurnTrigger.Incoming(conversation, batch, chat), inbox)
        }
    }

    private fun slackTurnCoordinator(agent: AgentTurnExecutor): TurnCoordinator {
        val config = agentConfig()
        return TurnCoordinator(
            SessionManager(
                FilesystemConversationStateStore(config, ChatPlatform.SLACK),
                virtualPathsFactory(config, ChatPlatform.SLACK),
                SessionContextCompactor { _, _, _ -> error("No compaction expected") },
                ProjectContexts(),
            ),
            TurnParticipation(config, DeterministicParticipationClassifier()) {
                error("No model classification expected")
            },
            agent,
            StubSkillsCatalog(),
        )
    }

    private class SteeringScript {
        val turnStarted = CompletableDeferred<Unit>()
        val allowDrain = CompletableDeferred<Unit>()
        var steeredIds = emptyList<String>()
            private set

        private val batches =
            listOf<suspend (Inbox, String) -> Unit>(
                    { inbox, sessionUid ->
                        turnStarted.complete(Unit)
                        allowDrain.await()
                        steeredIds = inbox.drain(sessionUid).map { it.chatEvent().message.id }
                    },
                    { _, _ -> },
                )
                .iterator()

        suspend fun runBatch(inbox: Inbox, sessionUid: String) = batches.next()(inbox, sessionUid)
    }

    private fun await(signal: CompletableDeferred<Unit>) = runBlocking {
        withTimeout(5_000) { signal.await() }
    }
}
