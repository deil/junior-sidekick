package com.github.uncomplexco.sidekick.adapters.slack

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.github.uncomplexco.sidekick.application.chat.ChannelKind
import com.github.uncomplexco.sidekick.application.chat.ChannelVisibility
import com.github.uncomplexco.sidekick.application.chat.ChatChannelDetails
import com.github.uncomplexco.sidekick.application.chat.ChatUserDetails
import com.github.uncomplexco.sidekick.application.conversation.MessageAuthor
import com.github.uncomplexco.sidekick.application.tools.slack.SlackUserTools
import com.github.uncomplexco.sidekick.application.utils.Loggers
import com.slack.api.methods.SlackApiException
import com.slack.api.methods.response.conversations.ConversationsInfoResponse
import com.slack.api.methods.response.users.UsersInfoResponse
import com.slack.api.model.Conversation
import com.slack.api.model.User
import java.io.IOException
import java.net.SocketTimeoutException
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.context.annotation.AnnotationConfigApplicationContext

private const val CHANNEL_ID = "C123"
private const val USER_ID = "U123"

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SlackApiClientTest {
    private lateinit var context: AnnotationConfigApplicationContext
    private lateinit var slackLookups: SlackApiClientImpl

    @BeforeAll
    fun startSpring() {
        context = AnnotationConfigApplicationContext(SlackApiClientConfiguration::class.java)
        slackLookups = context.getBean(SlackApiClientImpl::class.java)
    }

    @AfterAll
    fun stopSpring() {
        context.close()
    }

    @Test
    fun `recovers metadata after a socket timeout and an HTTP 503`() = runBlocking {
        val attempts =
            ArrayDeque<() -> ConversationsInfoResponse>(
                listOf(
                    { throw SocketTimeoutException("read timed out") },
                    { throw httpError(503) },
                    {
                        ConversationsInfoResponse().apply {
                            isOk = true
                            channel =
                                Conversation().apply {
                                    name = "platform"
                                    contextTeamId = "THOME"
                                    isPrivate = true
                                    isShared = true
                                }
                        }
                    },
                )
            )
        val slack = SlackActivityApi { 0 }.apply { channelDetails = { attempts.removeFirst()() } }

        val details = loadSlackChannelDetails(slackLookups.forClient { slack.client }, CHANNEL_ID)

        assertEquals(
            ChatChannelDetails(
                ChannelVisibility.PRIVATE,
                ChannelKind.CHANNEL,
                true,
                "THOME",
                "platform",
            ),
            details,
        )
        assertEquals(List(3) { CHANNEL_ID }, slack.requestedChannels)
    }

    @ParameterizedTest(name = "Slack {0} exhausts the three channel lookup attempts")
    @ValueSource(strings = ["internal_error", "service_unavailable", "external_channel_migrating"])
    fun `transient Slack errors exhaust the retry budget`(code: String) = runBlocking {
        val slack = SlackActivityApi { 0 }.apply { channelDetails = { rejected(code) } }

        val details = loadSlackChannelDetails(slackLookups.forClient { slack.client }, CHANNEL_ID)

        assertNull(details)
        assertEquals(List(3) { CHANNEL_ID }, slack.requestedChannels)
    }

    @ParameterizedTest(name = "Slack {0} ends the channel lookup after one attempt")
    @ValueSource(strings = ["invalid_auth", "missing_scope", "channel_not_found", "ratelimited"])
    fun `permanent Slack errors and application rate limits are not retried`(code: String) =
        runBlocking {
            val slack = SlackActivityApi { 0 }.apply { channelDetails = { rejected(code) } }

            val details =
                loadSlackChannelDetails(slackLookups.forClient { slack.client }, CHANNEL_ID)

            assertNull(details)
            assertEquals(listOf(CHANNEL_ID), slack.requestedChannels)
        }

    @ParameterizedTest(name = "HTTP {0} ends the channel lookup after one attempt")
    @ValueSource(ints = [403, 429])
    fun `permanent HTTP errors and rate limits fail without waiting for Retry-After`(status: Int) =
        runBlocking {
            val slack =
                SlackActivityApi { 0 }
                    .apply {
                        channelDetails = { throw httpError(status, retryAfter = "60") }
                    }

            val details =
                withTimeout(5_000) {
                    loadSlackChannelDetails(slackLookups.forClient { slack.client }, CHANNEL_ID)
                }

            assertNull(details)
            assertEquals(listOf(CHANNEL_ID), slack.requestedChannels)
        }

    @Test
    fun `SDK cancellation propagates without a retry`() = runBlocking {
        val cancellation = CancellationException("lookup cancelled")
        val slack = SlackActivityApi { 0 }.apply { channelDetails = { throw cancellation } }

        val thrown =
            assertFailsWith<CancellationException> {
                loadSlackChannelDetails(slackLookups.forClient { slack.client }, CHANNEL_ID)
            }

        assertEquals(cancellation.message, thrown.message)
        assertEquals(listOf(CHANNEL_ID), slack.requestedChannels)
    }

    @Test
    fun `cancellation interrupts Spring backoff before another Slack request`() = runBlocking {
        val retryThread = CompletableDeferred<Thread>()
        val cancellation = CancellationException("cancelled during backoff")
        val slack =
            SlackActivityApi { 0 }
                .apply {
                    channelDetails = {
                        retryThread.complete(Thread.currentThread())
                        rejected("internal_error")
                    }
                }
        val lookup = async {
            loadSlackChannelDetails(slackLookups.forClient { slack.client }, CHANNEL_ID)
        }

        val thrown = cancelDuringBackoff(lookup, retryThread, cancellation)

        assertEquals(cancellation.message, thrown.message)
        assertEquals(listOf(CHANNEL_ID), slack.requestedChannels)
    }

    @Test
    fun `unrelated exceptions propagate without a retry`() = runBlocking {
        val failure = IllegalStateException("unexpected failure")
        val slack = SlackActivityApi { 0 }.apply { channelDetails = { throw failure } }

        val thrown =
            assertFailsWith<IllegalStateException> {
                loadSlackChannelDetails(slackLookups.forClient { slack.client }, CHANNEL_ID)
            }

        assertEquals(failure.message, thrown.message)
        assertEquals(listOf(CHANNEL_ID), slack.requestedChannels)
    }

    @Test
    fun `a successful response without a channel returns null without a retry`() = runBlocking {
        val slack =
            SlackActivityApi { 0 }
                .apply {
                    channelDetails = { ConversationsInfoResponse().apply { isOk = true } }
                }

        val details = loadSlackChannelDetails(slackLookups.forClient { slack.client }, CHANNEL_ID)

        assertNull(details)
        assertEquals(listOf(CHANNEL_ID), slack.requestedChannels)
    }

    @Test
    fun `maps user metadata after transient Slack and socket failures`() = runBlocking {
        val attempts =
            ArrayDeque<() -> UsersInfoResponse>(
                listOf(
                    { rejectedUser("internal_error") },
                    { throw SocketTimeoutException("read timed out") },
                    {
                        UsersInfoResponse().apply {
                            isOk = true
                            user =
                                User().apply {
                                    teamId = "THOME"
                                    realName = "Ada Lovelace"
                                    profile = User.Profile().apply { email = "ada@example.com" }
                                    isBot = true
                                    isRestricted = true
                                }
                        }
                    },
                )
            )
        val slack = SlackActivityApi { 0 }.apply { userDetails = { attempts.removeFirst()() } }

        val details = loadSlackUserDetails(slackLookups.forClient { slack.client }, USER_ID)

        assertEquals(
            ChatUserDetails("Ada Lovelace", "ada@example.com", "THOME", true, true),
            details,
        )
        assertEquals(List(3) { USER_ID }, slack.requestedUsers)
    }

    @Test
    fun `user metadata is absent after three transient Slack errors`() = runBlocking {
        val slack =
            SlackActivityApi { 0 }.apply { userDetails = { rejectedUser("service_unavailable") } }

        val details = loadSlackUserDetails(slackLookups.forClient { slack.client }, USER_ID)

        assertNull(details)
        assertEquals(List(3) { USER_ID }, slack.requestedUsers)
    }

    @ParameterizedTest(name = "Slack {0} ends the user lookup after one attempt")
    @ValueSource(strings = ["invalid_auth", "missing_scope", "user_not_found", "ratelimited"])
    fun `permanent user errors are not retried`(code: String) = runBlocking {
        val slack = SlackActivityApi { 0 }.apply { userDetails = { rejectedUser(code) } }

        val details = loadSlackUserDetails(slackLookups.forClient { slack.client }, USER_ID)

        assertNull(details)
        assertEquals(listOf(USER_ID), slack.requestedUsers)
    }

    @Test
    fun `user lookup HTTP 429 fails without waiting for Retry-After`() = runBlocking {
        val slack =
            SlackActivityApi { 0 }
                .apply {
                    userDetails = { throw httpError(429, retryAfter = "60") }
                }

        val details =
            withTimeout(5_000) {
                loadSlackUserDetails(slackLookups.forClient { slack.client }, USER_ID)
            }

        assertNull(details)
        assertEquals(listOf(USER_ID), slack.requestedUsers)
    }

    @Test
    fun `cancelling user metadata lookup interrupts Spring backoff`() = runBlocking {
        val retryThread = CompletableDeferred<Thread>()
        val cancellation = CancellationException("cancelled during user lookup backoff")
        val slack =
            SlackActivityApi { 0 }
                .apply {
                    userDetails = {
                        retryThread.complete(Thread.currentThread())
                        throw httpError(503)
                    }
                }
        val lookup = async {
            loadSlackUserDetails(slackLookups.forClient { slack.client }, USER_ID)
        }

        val thrown = cancelDuringBackoff(lookup, retryThread, cancellation)

        assertEquals(cancellation.message, thrown.message)
        assertEquals(listOf(USER_ID), slack.requestedUsers)
    }

    @Test
    fun `Slack user search by ID uses the retrying lookup`() = runBlocking {
        val attempts =
            ArrayDeque<() -> UsersInfoResponse>(
                listOf(
                    { throw httpError(503) },
                    {
                        UsersInfoResponse().apply {
                            isOk = true
                            user = User().apply { id = USER_ID }
                        }
                    },
                )
            )
        val slack = SlackActivityApi { 0 }.apply { userDetails = { attempts.removeFirst()() } }
        val tool = SlackUserTools(slack.client, slackLookups.forClient { slack.client })

        val result = tool.slackUserSearch(userId = USER_ID)

        assertEquals(USER_ID, result.users.single().id)
        assertEquals(List(2) { USER_ID }, slack.requestedUsers)
    }

    @Test
    fun `a non-network IOException ends user metadata lookup after one attempt`() = runBlocking {
        val slack =
            SlackActivityApi { 0 }
                .apply {
                    userDetails = { throw IOException("cannot decode response") }
                }

        val details = loadSlackUserDetails(slackLookups.forClient { slack.client }, USER_ID)

        assertNull(details)
        assertEquals(listOf(USER_ID), slack.requestedUsers)
    }

    @ParameterizedTest(name = "HTTP {0} logs Retry-After and its cause on each failed attempt")
    @CsvSource("429, 1", "503, 3")
    fun `HTTP failure logs retain Retry-After and the exception`(status: Int, attempts: Int) =
        runBlocking {
            val slack =
                SlackActivityApi { 0 }
                    .apply {
                        channelDetails = { throw httpError(status, retryAfter = "60") }
                    }
            val logger = Loggers.SLACK as Logger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(appender)

            try {
                loadSlackChannelDetails(slackLookups.forClient { slack.client }, CHANNEL_ID)
            } finally {
                logger.detachAppender(appender)
                appender.stop()
            }

            val failures = appender.list.filter { it.throwableProxy != null }
            assertEquals(attempts, failures.size)
            failures.forEach {
                assertContains(it.formattedMessage, "HTTP $status")
                assertContains(it.formattedMessage, "retryAfter=60")
                assertEquals(SlackApiException::class.java.name, it.throwableProxy.className)
            }
        }

    @Test
    fun `message author recovers from a temporary lookup error and caches the recovered name`() =
        runBlocking {
            val userId = "UAUTHOR_RECOVERED"
            val slack = SlackActivityApi { 0 }
            val success = slack.userDetails
            val responses = ArrayDeque(listOf(rejectedUser("internal_error"), success(userId)))
            slack.userDetails = { responses.removeFirst() }
            val client = slackLookups.forClient { slack.client }

            val author = toMessageAuthor(userId, client)
            val cachedAuthor = toMessageAuthor(userId, client)

            assertEquals(MessageAuthor(userId, "User"), author)
            assertEquals(author, cachedAuthor)
            assertEquals(listOf(userId, userId), slack.requestedUsers)
        }

    @Test
    fun `message author fallback after exhausted lookup is not cached`() = runBlocking {
        val userId = "UAUTHOR_FAILED"
        val slack = SlackActivityApi { 0 }
        val success = slack.userDetails
        val responses = ArrayDeque(List(3) { rejectedUser("internal_error") } + success(userId))
        slack.userDetails = { responses.removeFirst() }
        val client = slackLookups.forClient { slack.client }

        val fallback = toMessageAuthor(userId, client)
        val recovered = toMessageAuthor(userId, client)

        assertEquals(MessageAuthor(userId, null), fallback)
        assertEquals(MessageAuthor(userId, "User"), recovered)
        assertEquals(List(4) { userId }, slack.requestedUsers)
    }

    private suspend fun cancelDuringBackoff(
        lookup: Deferred<*>,
        retryThread: CompletableDeferred<Thread>,
        cancellation: CancellationException,
    ): CancellationException {
        withTimeout(5_000) {
            val thread = retryThread.await()
            while (thread.state != Thread.State.TIMED_WAITING) yield()
            lookup.cancel(cancellation)
        }
        return assertFailsWith<CancellationException> { lookup.await() }
    }

    private fun rejected(code: String) = ConversationsInfoResponse().apply { error = code }

    private fun rejectedUser(code: String) = UsersInfoResponse().apply { error = code }

    private fun httpError(status: Int, retryAfter: String? = null): SlackApiException {
        val response =
            Response.Builder()
                .request(Request.Builder().url("https://slack.com/api/conversations.info").build())
                .protocol(Protocol.HTTP_1_1)
                .code(status)
                .message("")
        retryAfter?.let { response.header("Retry-After", it) }
        return SlackApiException(response.build(), "", null)
    }
}
